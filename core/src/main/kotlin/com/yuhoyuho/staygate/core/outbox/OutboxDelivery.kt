package com.yuhoyuho.staygate.core.outbox

import com.mongodb.ErrorCategory
import com.mongodb.MongoBulkWriteException
import com.mongodb.MongoWriteException
import com.mongodb.client.model.BulkWriteOptions
import com.mongodb.client.model.FindOneAndUpdateOptions
import com.mongodb.client.model.UpdateOneModel
import com.mongodb.client.model.IndexModel
import com.mongodb.client.model.IndexOptions
import com.mongodb.client.model.Indexes
import com.mongodb.client.model.ReturnDocument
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

    /**
     * 대상이 [confirmedVersion]까지 반영했음을 기록한다. lease를 쥔 워커만 할 수 있다 (`leaseToken` 조건).
     * 보내는 동안 새 변경이 들어와 `targetVersion > sentVersion`이면 PENDING으로 바로 다시 열고, 아니면 DONE.
     * 반환값은 갱신 **전** 문서(전파 지연 계산용 pendingSince). lease를 잃었으면 null이고 아무것도 바꾸지 않는다.
     *
     * 남은 목표가 있으면 pendingSince를 [readAt](보낼 상태를 읽은 시각)으로 옮긴다. 남은 변경은 그 뒤에 커밋됐으므로
     * 실제보다 조금 이른(보수적) 기준이다. 예전 값을 그대로 두면 계속 바뀌는 리소스의 지연이 끝없이 커 보인다 (Phase 2 실험에서 확인).
     */
    fun complete(job: OutboxDelivery, confirmedVersion: Long, commandId: String?, now: Instant, readAt: Instant = now): OutboxDelivery? {
        val nowDate = Date.from(now)
        val remaining = Document("\$gt", listOf("\$targetVersion", "\$sentVersion"))
        val pipeline = listOf(
            Document("\$set", Document("sentVersion", Document("\$max", listOf("\$sentVersion", confirmedVersion)))),
            Document(
                "\$set",
                Document()
                    .append("status", cond(remaining, DeliveryStatus.PENDING.name, DeliveryStatus.DONE.name))
                    .append("nextAttemptAt", nowDate)
                    .append("attempts", 0)
                    .append("pendingSince", cond(remaining, Date.from(readAt), "\$\$REMOVE"))
                    .append("lastCommandId", commandId)
                    .append("updatedAt", nowDate),
            ),
            Document("\$unset", listOf("leaseToken", "leaseUntil", "lastError")),
        )
        val before = mongoTemplate.getCollection(OutboxDelivery.COLLECTION).findOneAndUpdate(
            Document(mapOf("_id" to id(job.deliveryJobId), "leaseToken" to job.leaseToken)),
            pipeline,
            FindOneAndUpdateOptions().returnDocument(ReturnDocument.BEFORE),
        ) ?: return null
        return mongoTemplate.converter.read(OutboxDelivery::class.java, before)
    }

    /** 실패 기록. [dlq]면 DLQ로, 아니면 [nextAttemptAt]에 다시 시도하도록 PENDING으로 둔다. lease를 잃었으면 false. */
    fun fail(job: OutboxDelivery, commandId: String?, error: String, now: Instant, nextAttemptAt: Instant, dlq: Boolean): Boolean =
        mongoTemplate.updateFirst(
            Query(Criteria.where("_id").`is`(job.deliveryJobId).and("leaseToken").`is`(job.leaseToken)),
            Update()
                .set("status", if (dlq) DeliveryStatus.DLQ else DeliveryStatus.PENDING)
                .inc("attempts", 1)
                .set("nextAttemptAt", nextAttemptAt)
                .set("lastError", error.take(500))
                .set("lastCommandId", commandId)
                .set("updatedAt", now)
                .unset("leaseToken")
                .unset("leaseUntil"),
            OutboxDelivery::class.java,
        ).matchedCount == 1L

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
    ): Boolean {
        val nowDate = Date.from(now)
        val filter = Document(
            mapOf(
                "destination" to destination, "resourceType" to resourceType.name, "resourceKey" to resourceKey,
                "status" to Document("\$ne", DeliveryStatus.IN_FLIGHT.name),
                "updatedAt" to Document("\$lte", Date.from(snapshotAt)),
            ),
        )
        val waiting = Document("\$eq", listOf("\$status", DeliveryStatus.PENDING.name))
        val set = Document()
            .append("targetVersion", Document("\$max", listOf("\$targetVersion", coreVersion)))
            .append("sentVersion", sentVersion)
            .append("status", DeliveryStatus.PENDING.name)
            .append("attempts", cond(waiting, "\$attempts", 0))
            .append("nextAttemptAt", cond(waiting, "\$nextAttemptAt", nowDate))
            .append("pendingSince", Document("\$ifNull", listOf("\$pendingSince", nowDate)))
            .append("updatedAt", nowDate)
        return try {
            mongoTemplate.getCollection(OutboxDelivery.COLLECTION).updateOne(filter, listOf(Document("\$set", set)), UpdateOptions().upsert(true))
            true
        } catch (e: MongoWriteException) {
            // 필터가 IN_FLIGHT·스냅샷 뒤 갱신을 빼므로 그런 문서가 있으면 upsert가 새 문서를 넣으려다 unique 충돌이 난다 → 건드리지 않음
            if (e.error.category != ErrorCategory.DUPLICATE_KEY) throw e
            false
        }
    }

    // upsert로 만든 문서의 _id는 ObjectId다. 드라이버 컬렉션을 직접 쓸 때는 Spring처럼 직접 바꿔 준다
    private fun id(deliveryJobId: String): Any = if (ObjectId.isValid(deliveryJobId)) ObjectId(deliveryJobId) else deliveryJobId

    private fun cond(condition: Any, then: Any, otherwise: Any) = Document("\$cond", listOf(condition, then, otherwise))
}
