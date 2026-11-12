package com.yuhoyuho.staygate.core.outbox

import com.mongodb.ErrorCategory
import com.mongodb.MongoWriteException
import com.mongodb.client.model.FindOneAndUpdateOptions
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
import org.springframework.data.mongodb.core.mapping.Document as MongoDocument

/**
 * 전달 작업 상태. "보낼 것이 있음" ⇔ `targetVersion > sentVersion`이고, [status]는 워커의 처리 상태다 (구현 명세 3절).
 * - PENDING: `nextAttemptAt` 이후 워커가 가져갈 수 있음
 * - IN_FLIGHT: 워커가 lease를 잡고 보내는 중. lease가 끝나면 다른 워커가 다시 가져간다 (크래시 복구)
 * - DONE: 목표 버전까지 반영 확인
 * - DLQ: 재시도 한도 초과·계약 오류. 새 버전이나 대사가 다시 연다 (ADR 0008-7)
 */
enum class DeliveryStatus { PENDING, IN_FLIGHT, DONE, DLQ }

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
    fun enqueue(destination: String, resourceType: ResourceType, resourceKey: String, version: Long, occurredAt: Instant, now: Instant) {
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
        val collection = mongoTemplate.getCollection(OutboxDelivery.COLLECTION)
        val upsert = { collection.updateOne(filter, listOf(Document("\$set", set)), UpdateOptions().upsert(true)) }
        try {
            upsert()
        } catch (e: MongoWriteException) {
            // 같은 키를 동시에 upsert하면 한쪽이 unique 충돌을 받는다. 그때는 문서가 이미 있으므로 한 번 더 하면 갱신이 된다
            if (e.error.category != ErrorCategory.DUPLICATE_KEY) throw e
            upsert()
        }
    }

    /**
     * 보낼 작업을 최대 [limit]건 잡는다 (구현 명세 4.2 claim). 작업마다 `findAndModify` 한 번이라 두 워커가 같은 작업을 잡지 않는다.
     * 대상: PENDING이고 다음 시도 시각이 됨, 또는 IN_FLIGHT인데 lease가 끝남(잡은 워커가 죽음 → 크래시 복구).
     */
    fun claim(destination: String, now: Instant, lease: Duration, limit: Int): List<OutboxDelivery> {
        val claimed = mutableListOf<OutboxDelivery>()
        while (claimed.size < limit) {
            val query = Query(
                Criteria.where("destination").`is`(destination).orOperator(
                    Criteria.where("status").`is`(DeliveryStatus.PENDING).and("nextAttemptAt").lte(now),
                    Criteria.where("status").`is`(DeliveryStatus.IN_FLIGHT).and("leaseUntil").lte(now),
                ),
            ).with(Sort.by("nextAttemptAt"))
            val update = Update()
                .set("status", DeliveryStatus.IN_FLIGHT)
                .set("leaseUntil", now.plus(lease))
                .set("leaseToken", UUID.randomUUID().toString())
                .set("updatedAt", now)
            claimed += mongoTemplate.findAndModify(query, update, FindAndModifyOptions.options().returnNew(true), OutboxDelivery::class.java)
                ?: break
        }
        return claimed
    }

    /**
     * 대상이 [confirmedVersion]까지 반영했음을 기록한다. lease를 쥔 워커만 할 수 있다 (`leaseToken` 조건).
     * 보내는 동안 새 변경이 들어와 `targetVersion > sentVersion`이면 PENDING으로 바로 다시 열고, 아니면 DONE.
     * 반환값은 갱신 **전** 문서(전파 지연 계산용 pendingSince). lease를 잃었으면 null이고 아무것도 바꾸지 않는다.
     */
    fun complete(job: OutboxDelivery, confirmedVersion: Long, commandId: String?, now: Instant): OutboxDelivery? {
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
                    .append("pendingSince", cond(remaining, "\$pendingSince", "\$\$REMOVE"))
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
     * (대상이 상태를 잃었으면 -1). IN_FLIGHT 작업은 건드리지 않는다 (다음 주기에 다시 판단). 다시 열었으면 true.
     * 작업이 없으면 만든다 (한 번도 바뀌지 않은 시드 재고는 outbox 이벤트가 없어 작업도 없다).
     */
    fun reopen(destination: String, resourceType: ResourceType, resourceKey: String, coreVersion: Long, sentVersion: Long, now: Instant): Boolean {
        val nowDate = Date.from(now)
        val filter = Document(
            mapOf(
                "destination" to destination, "resourceType" to resourceType.name, "resourceKey" to resourceKey,
                "status" to Document("\$ne", DeliveryStatus.IN_FLIGHT.name),
            ),
        )
        val set = Document()
            .append("targetVersion", Document("\$max", listOf("\$targetVersion", coreVersion)))
            .append("sentVersion", sentVersion)
            .append("status", DeliveryStatus.PENDING.name)
            .append("attempts", 0)
            .append("nextAttemptAt", nowDate)
            .append("pendingSince", Document("\$ifNull", listOf("\$pendingSince", nowDate)))
            .append("updatedAt", nowDate)
        return try {
            mongoTemplate.getCollection(OutboxDelivery.COLLECTION).updateOne(filter, listOf(Document("\$set", set)), UpdateOptions().upsert(true))
            true
        } catch (e: MongoWriteException) {
            // 필터가 IN_FLIGHT를 빼므로 IN_FLIGHT 문서가 있으면 upsert가 새 문서를 넣으려다 unique 충돌이 난다 → 건드리지 않음
            if (e.error.category != ErrorCategory.DUPLICATE_KEY) throw e
            false
        }
    }

    // upsert로 만든 문서의 _id는 ObjectId다. 드라이버 컬렉션을 직접 쓸 때는 Spring처럼 직접 바꿔 준다
    private fun id(deliveryJobId: String): Any = if (ObjectId.isValid(deliveryJobId)) ObjectId(deliveryJobId) else deliveryJobId

    private fun cond(condition: Any, then: Any, otherwise: Any) = Document("\$cond", listOf(condition, then, otherwise))
}
