package com.yuhoyuho.staygate.core.outbox

import com.mongodb.ErrorCategory
import com.mongodb.MongoBulkWriteException
import com.mongodb.client.model.BulkWriteOptions
import com.mongodb.client.model.UpdateOneModel
import com.mongodb.client.model.IndexModel
import com.mongodb.client.model.IndexOptions
import com.mongodb.client.model.Indexes
import com.mongodb.client.model.UpdateOptions
import com.yuhoyuho.staygate.contracts.channel.ResourceType
import com.yuhoyuho.staygate.core.common.mongo.CollectionSpec
import org.bson.Document
import org.bson.types.ObjectId
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.data.annotation.Id
import org.springframework.data.domain.Sort
import org.springframework.data.mongodb.core.FindAndModifyOptions
import org.springframework.data.mongodb.core.MongoTemplate
import org.springframework.data.mongodb.core.query.Criteria
import org.springframework.data.mongodb.core.query.Query
import org.springframework.data.mongodb.core.query.Update
import org.springframework.stereotype.Component
import java.time.Duration
import java.time.Instant
import java.util.Date
import java.util.UUID
import java.util.concurrent.Executors
import org.springframework.data.mongodb.core.mapping.Document as MongoDocument

/**
 * 전달 작업 상태. "보낼 것이 있음" ⇔ `targetVersion > sentVersion`이고, [status]는 워커의 처리 상태다 (구현 명세 3절).
 * - PENDING: `nextAttemptAt` 이후 워커가 가져갈 수 있음
 * - IN_FLIGHT: 워커가 lease를 잡고 보내는 중. lease가 끝나면 다른 워커가 다시 가져간다 (크래시 복구)
 * - DONE: 목표 버전까지 반영 확인
 * - DLQ: 재시도 한도 초과·계약 오류. 새 버전이나 대사가 다시 연다 (ADR 0008-7)
 */
enum class DeliveryStatus { PENDING, IN_FLIGHT, DONE, DLQ }

/** 워커가 배치에서 얻은 작업 하나의 결과 (DeliveryStore.recordAll이 bulk 한 번으로 기록한다, ADR 0010-2). */
sealed interface DeliveryOutcome {
    val job: OutboxDelivery
    val commandId: String?
}

/** 대상이 [confirmedVersion]까지 반영했음 (적용·재반환·STALE·이미 반영됨). [readAt]은 보낼 상태를 읽은 시각. */
data class Confirmed(override val job: OutboxDelivery, val confirmedVersion: Long, override val commandId: String?, val readAt: Instant) : DeliveryOutcome

/** 전송 실패. [dlq]면 DLQ, 아니면 [nextAttemptAt]에 다시 시도. */
data class Failed(
    override val job: OutboxDelivery,
    override val commandId: String?,
    val error: String,
    val nextAttemptAt: Instant,
    val dlq: Boolean,
) : DeliveryOutcome

/** 대사가 다시 열 키 하나 (DeliveryStore.reopenAll). [sentVersion]은 대상이 실제로 반영한 버전 (상태를 잃었으면 -1). */
data class Reopen(val resourceKey: String, val coreVersion: Long, val sentVersion: Long)

/** 대상 하나에 합칠 변경 하나 (디스패처 → DeliveryStore.enqueueAll). */
data class DeliveryChange(
    val destination: String,
    val resourceType: ResourceType,
    val resourceKey: String,
    val version: Long,
    val occurredAt: Instant,
)

/**
 * 대상(채널) × 리소스마다 하나인 전달 작업 (ADR 0008-2). `_id`가 deliveryJobId이고 재시도·최신 상태 교체에도 바뀌지 않는다.
 * - [sentVersion]: 대상이 반영했다고 확인된 최대 버전 (단조 증가. 대사가 대상의 상태 유실을 발견했을 때만 낮춘다)
 * - [pendingSince]: 아직 반영 확인되지 않은 가장 오래된 변경의 occurredAt. 전파 지연 지표의 기준 (보수적, 최악 기준)
 */
@MongoDocument(OutboxDelivery.COLLECTION)
data class OutboxDelivery(
    @Id val deliveryJobId: String,
    val destination: String,
    val resourceType: ResourceType,
    val resourceKey: String,
    val targetVersion: Long,
    val sentVersion: Long,
    val status: DeliveryStatus,
    val attempts: Int,
    val nextAttemptAt: Instant,
    val leaseUntil: Instant? = null,
    val leaseToken: String? = null,
    val lastCommandId: String? = null,
    val lastError: String? = null,
    val pendingSince: Instant? = null,
    val updatedAt: Instant,
) {
    companion object {
        const val COLLECTION = "outbox_deliveries"
    }
}

@Configuration(proxyBeanMethods = false)
class OutboxDeliverySchema {
    @Bean
    fun outboxDeliveriesSpec() = CollectionSpec(
        OutboxDelivery.COLLECTION,
        listOf(
            IndexModel(
                Indexes.ascending("destination", "resourceType", "resourceKey"),
                IndexOptions().name("destination_resource").unique(true),
            ),
            // 워커: 대상별 PENDING && nextAttemptAt <= now
            IndexModel(Indexes.ascending("destination", "status", "nextAttemptAt"), IndexOptions().name("destination_status_next")),
            // 워커: lease가 끝난 IN_FLIGHT (크래시 복구)
            IndexModel(Indexes.ascending("status", "leaseUntil"), IndexOptions().name("status_lease_until")),
        ),
    )
}

@Component
class DeliveryStore(private val mongoTemplate: MongoTemplate) {

    /**
     * 변경 하나를 대상의 전달 작업에 합친다 (구현 명세 4.1). 트랜잭션 없이 단일 문서 원자 연산 하나로 처리하고,
     * 같은 입력을 다시 넣어도 결과가 같다 (`$max`·`$min`·조건식만 쓴다).
     * - 없으면 PENDING으로 만든다
     * - `targetVersion = max(targetVersion, version)`
     * - DONE·DLQ인데 `sentVersion < version`이면 다시 연다 (PENDING, attempts 0, nextAttemptAt now)
     * - IN_FLIGHT는 상태를 건드리지 않는다. 워커가 완료 처리 때 targetVersion을 다시 본다
     * - `sentVersion < version`일 때만 pendingSince를 앞당긴다 (이미 반영된 오래된 이벤트가 지연을 부풀리지 않게)
     *
     * 파이프라인 업데이트가 필요해 드라이버 컬렉션을 직접 쓴다. 도메인 트랜잭션 밖의 연산이라 세션에 묶일 필요가 없다.
     */
    fun enqueue(destination: String, resourceType: ResourceType, resourceKey: String, version: Long, occurredAt: Instant, now: Instant) =
        enqueueAll(listOf(DeliveryChange(destination, resourceType, resourceKey, version, occurredAt)), now)

    /**
     * 여러 변경을 bulk 한 번으로 합친다 (순서 있음 = 같은 키의 upsert가 서로 경합하지 않는다).
     * 다른 프로세스와 같은 키를 동시에 처음 만들면 unique 충돌이 날 수 있다 → 실패한 것만 한 건씩 다시 보낸다 (그때는 문서가 이미 있다).
     */
    fun enqueueAll(changes: List<DeliveryChange>, now: Instant) {
        if (changes.isEmpty()) return
        // 대상(채널)끼리는 같은 문서를 건드리지 않는다 → 대상별 bulk를 병렬로 보낸다.
        // 한 bulk 안에서 순차 upsert 수백 건이 디스패처 한 번 실행을 0.3~0.6초로 늘려 전파 지연의 절반을 차지했다 (Phase 2 실험)
        val byDestination = changes.groupBy { it.destination }.values.toList()
        if (byDestination.size == 1) {
            bulk(byDestination.single(), now)
        } else {
            byDestination.map { group -> bulkPool.submit { bulk(group, now) } }.forEach { it.get() }
        }
    }

    private val bulkPool = Executors.newFixedThreadPool(8) { r -> Thread(r, "delivery-enqueue").apply { isDaemon = true } }

    private fun bulk(changes: List<DeliveryChange>, now: Instant) {
        val models = changes.map { enqueueModel(it, now) }
        val collection = mongoTemplate.getCollection(OutboxDelivery.COLLECTION)
        try {
            collection.bulkWrite(models, BulkWriteOptions().ordered(true))
        } catch (e: MongoBulkWriteException) {
            if (e.writeErrors.any { ErrorCategory.fromErrorCode(it.code) != ErrorCategory.DUPLICATE_KEY }) throw e
            // ordered: 첫 오류 위치부터 나머지가 실행되지 않았다 → 그 위치부터 한 건씩 다시
            models.drop(e.writeErrors.minOf { it.index }).forEach { model ->
                try {
                    collection.bulkWrite(listOf(model))
                } catch (retry: MongoBulkWriteException) {
                    if (retry.writeErrors.any { ErrorCategory.fromErrorCode(it.code) != ErrorCategory.DUPLICATE_KEY }) throw retry
                    collection.bulkWrite(listOf(model))
                }
            }
        }
    }

    private fun enqueueModel(change: DeliveryChange, now: Instant): UpdateOneModel<Document> {
        val (destination, resourceType, resourceKey, version, occurredAt) = change
        val filter = Document(mapOf("destination" to destination, "resourceType" to resourceType.name, "resourceKey" to resourceKey))
        val sent = Document("\$ifNull", listOf("\$sentVersion", 0L))
        val isNew = Document("\$eq", listOf(Document("\$type", "\$status"), "missing"))
        val reopen = Document(
            "\$and",
            listOf(
                Document("\$in", listOf("\$status", listOf(DeliveryStatus.DONE.name, DeliveryStatus.DLQ.name))),
                Document("\$lt", listOf(sent, version)),
            ),
        )
        val open = Document("\$or", listOf(isNew, reopen))
        val nowDate = Date.from(now)
        val occurred = Date.from(occurredAt)
        val set = Document()
            .append("targetVersion", Document("\$max", listOf("\$targetVersion", version)))
            .append("sentVersion", sent)
            .append("status", cond(open, DeliveryStatus.PENDING.name, "\$status"))
            .append("attempts", cond(open, 0, "\$attempts"))
            .append("nextAttemptAt", cond(open, nowDate, "\$nextAttemptAt"))
            .append(
                "pendingSince",
                cond(
                    Document("\$lt", listOf(sent, version)),
                    Document("\$min", listOf(Document("\$ifNull", listOf("\$pendingSince", occurred)), occurred)),
                    "\$pendingSince",
                ),
            )
            .append("updatedAt", nowDate)
        return UpdateOneModel(filter, listOf(Document("\$set", set)), UpdateOptions().upsert(true))
    }

    /**
     * 보낼 작업을 최대 [limit]건 잡는다 (구현 명세 4.2 claim).
     * 대상: PENDING이고 다음 시도 시각이 됨, 또는 IN_FLIGHT인데 lease가 끝남(잡은 워커가 죽음 → 크래시 복구).
     *
     * 왕복 3번: 후보 id 조회 → 같은 조건을 다시 건 updateMany로 새 leaseToken 부여 → 그 토큰으로 조회.
     * 조건을 다시 걸므로 그 사이 다른 워커가 잡은 작업은 빠진다 (두 워커가 같은 작업을 잡지 않는다).
     * 처음에는 작업마다 findAndModify를 했는데, 실험(채널 8개 × 배치 50)에서 Mongo 왕복이 전파 지연을 키웠다.
     */
    fun claim(destination: String, now: Instant, lease: Duration, limit: Int): List<OutboxDelivery> {
        val claimable = Criteria.where("destination").`is`(destination).orOperator(
            Criteria.where("status").`is`(DeliveryStatus.PENDING).and("nextAttemptAt").lte(now),
            Criteria.where("status").`is`(DeliveryStatus.IN_FLIGHT).and("leaseUntil").lte(now),
        )
        val candidates = mongoTemplate.find(
            Query(claimable).with(Sort.by("nextAttemptAt")).limit(limit).apply { fields().include("_id") },
            Document::class.java,
            OutboxDelivery.COLLECTION,
        ).map { it.get("_id") }
        if (candidates.isEmpty()) return emptyList()
        val token = UUID.randomUUID().toString()
        mongoTemplate.updateMulti(
            Query(Criteria.where("_id").`in`(candidates)).addCriteria(claimable),
            Update()
                .set("status", DeliveryStatus.IN_FLIGHT)
                .set("leaseUntil", now.plus(lease))
                .set("leaseToken", token)
                .set("updatedAt", now),
            OutboxDelivery::class.java,
        )
        return mongoTemplate.find(Query(Criteria.where("leaseToken").`is`(token)), OutboxDelivery::class.java)
    }

    /** 대상이 [confirmedVersion]까지 반영했음을 기록한다 ([recordAll] 한 건). 기록했으면 [job], lease를 잃었으면 null. */
    fun complete(job: OutboxDelivery, confirmedVersion: Long, commandId: String?, now: Instant, readAt: Instant = now): OutboxDelivery? =
        job.takeIf { it.deliveryJobId in recordAll(listOf(Confirmed(job, confirmedVersion, commandId, readAt)), now) }

    /** 실패 기록 ([recordAll] 한 건). lease를 잃었으면 false. */
    fun fail(job: OutboxDelivery, commandId: String?, error: String, now: Instant, nextAttemptAt: Instant, dlq: Boolean): Boolean =
        job.deliveryJobId in recordAll(listOf(Failed(job, commandId, error, nextAttemptAt, dlq)), now)

    /**
     * 배치의 전달 결과를 순서 없는 bulk 한 번으로 기록한다 (ADR 0010-2). 반환값은 실제로 기록한 deliveryJobId.
     * 각 갱신은 lease를 쥔 워커만 할 수 있다 (`_id + leaseToken` 조건, 예전 작업마다의 갱신과 같다). 조건이 맞지 않은 작업은 바뀌지 않는다.
     * - [Confirmed]: `sentVersion = max(sentVersion, confirmedVersion)`. 보내는 동안 새 변경이 들어와 `targetVersion > sentVersion`이면
     *   PENDING으로 바로 다시 열고 pendingSince를 [Confirmed.readAt](보낼 상태를 읽은 시각)으로 옮긴다(남은 변경은 그 뒤에 커밋됐으므로 보수적).
     *   아니면 DONE. 예전 값을 그대로 두면 계속 바뀌는 리소스의 지연이 끝없이 커 보인다 (Phase 2 실험에서 확인)
     * - [Failed]: [Failed.dlq]면 DLQ, 아니면 [Failed.nextAttemptAt]에 다시 시도하도록 PENDING. attempts + 1
     *
     * 모두 맞았으면(matchedCount == 결과 수) 추가 조회가 없다. 하나라도 빠지면 갱신 때 함께 남긴 `completedLeaseToken`으로
     * 한 번 조회해 기록한 작업을 가린다 (lease를 잃은 작업은 다른 워커의 토큰을 갖고 있거나 그 워커가 기록했다).
     */
    fun recordAll(outcomes: List<DeliveryOutcome>, now: Instant): Set<String> {
        if (outcomes.isEmpty()) return emptySet()
        val nowDate = Date.from(now)
        val models = outcomes.map { outcome ->
            val filter = Document(mapOf("_id" to id(outcome.job.deliveryJobId), "leaseToken" to outcome.job.leaseToken))
            UpdateOneModel<Document>(filter, recordPipeline(outcome, nowDate))
        }
        val collection = mongoTemplate.getCollection(OutboxDelivery.COLLECTION)
        val matched = collection.bulkWrite(models, BulkWriteOptions().ordered(false)).matchedCount
        val ids = outcomes.map { it.job.deliveryJobId }
        if (matched == outcomes.size) return ids.toSet()
        val tokens = outcomes.mapNotNull { it.job.leaseToken }.distinct()
        return collection.find(Document(mapOf("_id" to Document("\$in", ids.map(::id)), "completedLeaseToken" to Document("\$in", tokens))))
            .projection(Document("_id", 1))
            .map { it.get("_id").let { v -> if (v is ObjectId) v.toHexString() else v.toString() } }
            .toSet()
    }

    /**
     * 결과를 기록하지 못한 작업을 lease 만료 전에 돌려놓는다 (구현 명세 Q2). 아직 이 워커의 lease를 쥔 작업만 바뀐다
     * (`_id + leaseToken` 조건). 시도 횟수는 그대로 두고 바로 다시 시도한다: 보내기는 성공했을 수 있다. 돌려놓은 건수.
     */
    fun release(jobs: List<OutboxDelivery>, now: Instant): Int {
        val tokens = jobs.mapNotNull { it.leaseToken }.distinct()
        if (tokens.isEmpty()) return 0
        return mongoTemplate.updateMulti(
            Query(Criteria.where("_id").`in`(jobs.map { it.deliveryJobId }).and("leaseToken").`in`(tokens).and("status").`is`(DeliveryStatus.IN_FLIGHT)),
            Update().set("status", DeliveryStatus.PENDING).set("nextAttemptAt", now).set("updatedAt", now).unset("leaseToken").unset("leaseUntil"),
            OutboxDelivery::class.java,
        ).modifiedCount.toInt()
    }

    private fun recordPipeline(outcome: DeliveryOutcome, nowDate: Date): List<Document> {
        val common = Document()
            .append("lastCommandId", outcome.commandId)
            .append("completedLeaseToken", outcome.job.leaseToken)
            .append("updatedAt", nowDate)
        val unset = Document("\$unset", listOf("leaseToken", "leaseUntil"))
        return when (outcome) {
            is Confirmed -> {
                val remaining = Document("\$gt", listOf("\$targetVersion", "\$sentVersion"))
                listOf(
                    Document("\$set", Document("sentVersion", Document("\$max", listOf("\$sentVersion", outcome.confirmedVersion)))),
                    Document(
                        "\$set",
                        common
                            .append("status", cond(remaining, DeliveryStatus.PENDING.name, DeliveryStatus.DONE.name))
                            .append("nextAttemptAt", nowDate)
                            .append("attempts", 0)
                            .append("pendingSince", cond(remaining, Date.from(outcome.readAt), "\$\$REMOVE"))
                            .append("lastError", "\$\$REMOVE"),
                    ),
                    unset,
                )
            }
            is Failed -> listOf(
                Document(
                    "\$set",
                    common
                        .append("status", if (outcome.dlq) DeliveryStatus.DLQ.name else DeliveryStatus.PENDING.name)
                        .append("attempts", Document("\$add", listOf(Document("\$ifNull", listOf("\$attempts", 0)), 1)))
                        .append("nextAttemptAt", Date.from(outcome.nextAttemptAt))
                        // 파이프라인에서 '$'로 시작하는 문자열은 필드 경로로 읽힌다 → 채널 응답 본문이 섞인 오류 문구는 $literal로 그대로 넣는다
                        .append("lastError", Document("\$literal", outcome.error.take(500))),
                ),
                unset,
            )
        }
    }

    /**
     * 대사가 찾은 불일치로 작업을 다시 연다 (구현 명세 7절). [sentVersion]은 대상이 실제로 반영한 버전으로 **낮출 수 있다**
     * (대상이 상태를 잃었으면 -1). 다시 열었으면 true. 작업이 없으면 만든다 (한 번도 바뀌지 않은 시드 재고는 outbox 이벤트가 없어 작업도 없다).
     * - IN_FLIGHT 작업은 건드리지 않는다 (다음 주기에 다시 판단)
     * - [snapshotAt](대사가 채널을 읽기 시작한 시각) 뒤에 갱신된 작업은 건드리지 않는다: 스냅샷 뒤에 워커가 반영을 끝냈을 수 있어
     *   스냅샷의 버전으로 sentVersion을 낮추면 같은 버전을 불필요하게 다시 보낸다
     * - 재시도 대기 중(PENDING)이면 시도 횟수·다음 시도 시각을 그대로 둔다: 백오프와 DLQ 상한이 30초마다 초기화되지 않게.
     *   DONE·DLQ·새 작업만 attempts 0, 바로 시도로 바꾼다
     */
    fun reopen(
        destination: String,
        resourceType: ResourceType,
        resourceKey: String,
        coreVersion: Long,
        sentVersion: Long,
        now: Instant,
        snapshotAt: Instant,
    ): Boolean = reopenAll(destination, resourceType, listOf(Reopen(resourceKey, coreVersion, sentVersion)), now, snapshotAt) == 1

    /**
     * [reopen]을 대상 하나의 여러 키에 대해 순서 없는 bulk 한 번으로 한다 (ADR 0010-4). 다시 연 작업 수를 돌려준다.
     * 조건과 결과 의미는 [reopen]과 같다: 필터가 IN_FLIGHT·스냅샷 뒤 갱신을 빼므로 그런 문서가 있으면 upsert가 새 문서를
     * 넣으려다 unique 충돌이 난다 → 그 키는 건드리지 않은 것으로 센다. 순서가 없으므로 한 키의 충돌이 다른 키를 막지 않는다.
     */
    fun reopenAll(destination: String, resourceType: ResourceType, items: List<Reopen>, now: Instant, snapshotAt: Instant): Int {
        if (items.isEmpty()) return 0
        val nowDate = Date.from(now)
        val snapshotDate = Date.from(snapshotAt)
        val waiting = Document("\$eq", listOf("\$status", DeliveryStatus.PENDING.name))
        val models = items.map { item ->
            val filter = Document(
                mapOf(
                    "destination" to destination, "resourceType" to resourceType.name, "resourceKey" to item.resourceKey,
                    "status" to Document("\$ne", DeliveryStatus.IN_FLIGHT.name),
                    "updatedAt" to Document("\$lte", snapshotDate),
                ),
            )
            val set = Document()
                .append("targetVersion", Document("\$max", listOf("\$targetVersion", item.coreVersion)))
                .append("sentVersion", item.sentVersion)
                .append("status", DeliveryStatus.PENDING.name)
                .append("attempts", cond(waiting, "\$attempts", 0))
                .append("nextAttemptAt", cond(waiting, "\$nextAttemptAt", nowDate))
                .append("pendingSince", Document("\$ifNull", listOf("\$pendingSince", nowDate)))
                .append("updatedAt", nowDate)
            UpdateOneModel<Document>(filter, listOf(Document("\$set", set)), UpdateOptions().upsert(true))
        }
        return try {
            mongoTemplate.getCollection(OutboxDelivery.COLLECTION).bulkWrite(models, BulkWriteOptions().ordered(false))
            items.size
        } catch (e: MongoBulkWriteException) {
            // 쓰기 확인 오류(writeConcernError)는 반영 여부를 모른다 → 다시 연 것으로 세지 않고 던진다 (코드 리뷰)
            if (e.writeConcernError != null || e.writeErrors.any { ErrorCategory.fromErrorCode(it.code) != ErrorCategory.DUPLICATE_KEY }) throw e
            items.size - e.writeErrors.size
        }
    }

    // upsert로 만든 문서의 _id는 ObjectId다. 드라이버 컬렉션을 직접 쓸 때는 Spring처럼 직접 바꿔 준다
    private fun id(deliveryJobId: String): Any = if (ObjectId.isValid(deliveryJobId)) ObjectId(deliveryJobId) else deliveryJobId

    private fun cond(condition: Any, then: Any, otherwise: Any) = Document("\$cond", listOf(condition, then, otherwise))
}
