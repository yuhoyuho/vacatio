package com.yuhoyuho.staygate.core.outbox

import com.mongodb.ErrorCategory
import com.mongodb.MongoWriteException
import com.mongodb.client.model.IndexModel
import com.mongodb.client.model.IndexOptions
import com.mongodb.client.model.Indexes
import com.mongodb.client.model.UpdateOptions
import com.yuhoyuho.staygate.contracts.channel.ResourceType
import com.yuhoyuho.staygate.core.common.mongo.CollectionSpec
import org.bson.Document
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.data.annotation.Id
import org.springframework.data.mongodb.core.MongoTemplate
import org.springframework.stereotype.Component
import java.time.Instant
import java.util.Date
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

    private fun cond(condition: Any, then: Any, otherwise: Any) = Document("\$cond", listOf(condition, then, otherwise))
}
