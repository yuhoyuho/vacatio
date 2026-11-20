package com.yuhoyuho.staygate.core.admin

import com.yuhoyuho.staygate.contracts.channel.ResourceType
import com.yuhoyuho.staygate.core.common.error.ErrorCode
import com.yuhoyuho.staygate.core.common.error.StayGateException
import com.yuhoyuho.staygate.core.common.time.nowMillis
import com.yuhoyuho.staygate.core.outbox.DeliveryStatus
import com.yuhoyuho.staygate.core.outbox.OutboxDelivery
import io.micrometer.core.instrument.MeterRegistry
import org.slf4j.LoggerFactory
import org.springframework.data.domain.Sort
import org.springframework.data.mongodb.core.FindAndModifyOptions
import org.springframework.data.mongodb.core.MongoTemplate
import org.springframework.data.mongodb.core.query.Criteria
import org.springframework.data.mongodb.core.query.Query
import org.springframework.data.mongodb.core.query.Update
import org.springframework.stereotype.Service
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.time.Clock
import java.time.Instant

/** 조회 구분 (구현 명세 5절). FAILED = 재시도를 기다리는 PENDING(시도한 적 있음), DLQ = 재시도 한도 초과·계약 오류. */
enum class DeliveryFilter { FAILED, DLQ }

data class DeliveryView(
    val deliveryJobId: String,
    val destination: String,
    val resourceType: ResourceType,
    val resourceKey: String,
    val targetVersion: Long,
    val sentVersion: Long,
    val status: DeliveryStatus,
    val attempts: Int,
    val nextAttemptAt: Instant,
    val lastError: String?,
    val pendingSince: Instant?,
    val updatedAt: Instant,
) {
    companion object {
        fun of(d: OutboxDelivery) = DeliveryView(
            d.deliveryJobId, d.destination, d.resourceType, d.resourceKey, d.targetVersion, d.sentVersion, d.status, d.attempts,
            d.nextAttemptAt, d.lastError, d.pendingSince, d.updatedAt,
        )
    }
}

data class DeliveryList(val items: List<DeliveryView>)

/**
 * 실패·DLQ 전달 조회와 수동 재처리 (PLAN 5.8, ADR 0012-11).
 * 재처리는 작업을 `PENDING, attempts 0, nextAttemptAt now`로 다시 열기만 한다. 보내는 일은 워커가 그때의 최신 상태로 한다
 * (전송 경로는 하나: 워커가 버전·commandId·lease 규칙을 지킨다). 조건부 갱신이라 워커가 잡은 작업(IN_FLIGHT)은 건드리지 않는다.
 */
@Service
class DeliveryAdminService(private val mongoTemplate: MongoTemplate, private val meterRegistry: MeterRegistry, private val clock: Clock) {

    fun list(filter: DeliveryFilter, destination: String?, limit: Int): DeliveryList {
        val criteria = when (filter) {
            DeliveryFilter.FAILED -> Criteria.where("status").`is`(DeliveryStatus.PENDING).and("attempts").gt(0)
            DeliveryFilter.DLQ -> Criteria.where("status").`is`(DeliveryStatus.DLQ)
        }
        destination?.let { criteria.and("destination").`is`(it) }
        val jobs = mongoTemplate.find(Query(criteria).with(Sort.by("updatedAt")).limit(limit.coerceIn(1, MAX_LIMIT)), OutboxDelivery::class.java)
        return DeliveryList(jobs.map(DeliveryView::of))
    }

    fun retry(id: String): DeliveryView = try {
        val now = clock.nowMillis()
        val reopened = mongoTemplate.findAndModify(
            Query(Criteria.where("_id").`is`(id).and("status").`in`(DeliveryStatus.PENDING, DeliveryStatus.DLQ)),
            Update().set("status", DeliveryStatus.PENDING).set("attempts", 0).set("nextAttemptAt", now).set("updatedAt", now),
            FindAndModifyOptions.options().returnNew(true),
            OutboxDelivery::class.java,
        )
        if (reopened == null) {
            val current = mongoTemplate.findById(id, OutboxDelivery::class.java)
                ?: throw StayGateException(ErrorCode.DELIVERY_NOT_FOUND, "전달 작업이 없습니다 id=$id")
            throw when (current.status) {
                DeliveryStatus.IN_FLIGHT -> StayGateException(ErrorCode.DELIVERY_IN_FLIGHT, "워커가 보내는 중입니다. lease가 끝난 뒤 다시 시도하세요 id=$id")
                else -> StayGateException(ErrorCode.NOTHING_TO_RETRY, "이미 반영이 확인된 작업입니다 id=$id (상태 유실은 대사가 다시 엽니다)")
            }
        }
        outcome("ok")
        log.info("전달 작업 수동 재처리 id={} destination={} resource={}", id, reopened.destination, reopened.resourceKey)
        DeliveryView.of(reopened)
    } catch (e: StayGateException) {
        outcome(e.code.name.lowercase())
        throw e
    }

    private fun outcome(outcome: String) = meterRegistry.counter("staygate.admin.actions", "action", "delivery_retry", "outcome", outcome).increment()

    private companion object {
        const val MAX_LIMIT = 500
        val log = LoggerFactory.getLogger(DeliveryAdminService::class.java)
    }
}

@RestController
@RequestMapping("/admin/deliveries")
class DeliveryAdminController(private val service: DeliveryAdminService) {

    @GetMapping
    fun list(
        @RequestParam(defaultValue = "DLQ") status: DeliveryFilter,
        @RequestParam(required = false) destination: String?,
        @RequestParam(defaultValue = "100") limit: Int,
    ): DeliveryList = service.list(status, destination, limit)

    @PostMapping("/{id}/retry")
    fun retry(@PathVariable id: String): DeliveryView = service.retry(id)
}
