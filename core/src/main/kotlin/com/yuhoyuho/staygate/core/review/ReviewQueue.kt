package com.yuhoyuho.staygate.core.review

import com.yuhoyuho.staygate.core.common.error.ErrorCode
import com.yuhoyuho.staygate.core.common.error.StayGateException
import com.yuhoyuho.staygate.core.common.time.nowMillis
import com.yuhoyuho.staygate.core.common.tx.TxRunner
import com.yuhoyuho.staygate.core.reservation.Reservation
import com.yuhoyuho.staygate.core.reservation.ReservationStatus
import com.yuhoyuho.staygate.core.reservation.ReservationStore
import com.yuhoyuho.staygate.core.reservation.TransitionService
import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import org.slf4j.LoggerFactory
import org.springframework.data.domain.Sort
import org.springframework.data.mongodb.core.MongoTemplate
import org.springframework.data.mongodb.core.query.Criteria
import org.springframework.data.mongodb.core.query.Query
import org.springframework.stereotype.Service
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.time.Clock
import java.time.Instant

/** 운영자 화면용 예약 요약. */
data class ReservationSummary(
    val reservationId: String,
    val status: ReservationStatus,
    val channel: String?,
    val externalReservationId: String?,
    val roomTypeId: String,
    val checkIn: String,
    val checkOut: String,
    val reportedTotal: Long?,
    val centralTotal: Long,
    val version: Long,
) {
    companion object {
        fun of(r: Reservation) = ReservationSummary(
            r.reservationId, r.status, r.channel, r.externalReservationId, r.roomTypeId, r.checkIn, r.checkOut, r.reportedTotal, r.priceSnapshot.total, r.version,
        )
    }
}

data class ReviewEntry(
    val id: String,
    val type: ReviewType,
    val status: ReviewStatus,
    val resolution: ReviewResolution?,
    val detail: String,
    val createdAt: Instant,
    val resolvedAt: Instant?,
    val reservation: ReservationSummary?,
)

data class ReviewList(val items: List<ReviewEntry>)

data class ReviewActionResult(val item: ReviewEntry, val reservation: ReservationSummary)

/**
 * 리뷰 큐 처리 (구현 명세 4.5, ADR 0012). 처리마다 한 트랜잭션: 항목 `OPEN → RESOLVED` 조건부 → 예약 조건부 전이.
 * - 수용(MODEL_B_CONFLICT): PENDING_REVIEW → CONFIRMED + 숙박일마다 SECURE. 한 날짜라도 매진이면 SOLD_OUT으로 트랜잭션 전체 abort
 *   → 항목 OPEN·예약 PENDING_REVIEW·모든 날짜 그대로
 * - 거절(MODEL_B_CONFLICT): PENDING_REVIEW → REJECTING. 전달 워커가 채널에 보내고(취소 요청), 채널의 취소 웹훅이 와야 REJECTED (D-7)
 * - 확인(PRICE_MISMATCH): 항목만 닫는다. 예약은 그대로
 * 같은 항목을 두 처리가 동시에 바꾸면 쓰기 충돌 → 재시도 → 늦은 쪽은 이미 닫힌 항목을 보고 409 REVIEW_ALREADY_RESOLVED.
 */
@Service
class ReviewQueueService(
    private val txRunner: TxRunner,
    private val mongoTemplate: MongoTemplate,
    private val reviews: ReviewItemStore,
    private val reservations: ReservationStore,
    private val transitions: TransitionService,
    private val meterRegistry: MeterRegistry,
    private val clock: Clock,
) {
    init {
        // 지금 열린 항목 수 (P9). 조회 시점마다 인덱스(status_created_at)로 센다
        ReviewType.entries.forEach { type ->
            Gauge.builder("staygate.review.open") { openCount(type).toDouble() }.tag("type", type.name).register(meterRegistry)
        }
    }

    private fun openCount(type: ReviewType): Long = try {
        mongoTemplate.count(Query(Criteria.where("status").`is`(ReviewStatus.OPEN).and("type").`is`(type)), ReviewItem::class.java)
    } catch (e: RuntimeException) {
        -1 // 조회 실패를 0으로 보이지 않게 한다
    }

    fun list(status: ReviewStatus?, type: ReviewType?, limit: Int): ReviewList {
        val criteria = Criteria().apply {
            status?.let { and("status").`is`(it) }
            type?.let { and("type").`is`(it) }
        }
        val items = mongoTemplate.find(Query(criteria).with(Sort.by("createdAt")).limit(limit.coerceIn(1, MAX_LIMIT)), ReviewItem::class.java)
        val byId = mongoTemplate.find(Query(Criteria.where("_id").`in`(items.map { it.reservationId })), Reservation::class.java).associateBy { it.reservationId }
        return ReviewList(items.map { entry(it, byId[it.reservationId]) })
    }

    fun accept(id: String): ReviewActionResult = act(id, "accept", setOf(ReviewType.MODEL_B_CONFLICT), ReviewResolution.ACCEPTED) { r, now ->
        transitions.acceptWithin(r.reservationId, now)
    }

    fun reject(id: String): ReviewActionResult = act(id, "reject", setOf(ReviewType.MODEL_B_CONFLICT), ReviewResolution.REJECTED) { r, now ->
        transitions.moveWithin(r.reservationId, ReservationStatus.PENDING_REVIEW, ReservationStatus.REJECTING, now)
    }

    /** 확인 처리: 항목만 닫고 예약은 그대로. 가격 불일치, 배정 실패·회수 미확인(현장 조치 완료, ADR 0013-10·11). */
    fun acknowledge(id: String): ReviewActionResult = act(id, "acknowledge", ACKNOWLEDGEABLE, ReviewResolution.ACKNOWLEDGED) { r, _ -> r }

    private fun act(
        id: String,
        action: String,
        allowedTypes: Set<ReviewType>,
        resolution: ReviewResolution,
        change: (Reservation, Instant) -> Reservation?,
    ): ReviewActionResult = try {
        txRunner.run("review-$action") {
            val now = clock.nowMillis()
            val item = reviews.find(id) ?: throw StayGateException(ErrorCode.REVIEW_NOT_FOUND, "리뷰 항목이 없습니다 id=$id")
            if (item.type !in allowedTypes) throw StayGateException(ErrorCode.REVIEW_TYPE_MISMATCH, "${item.type} 항목은 $action 할 수 없습니다 id=$id")
            val resolved = reviews.resolve(id, resolution, now) ?: throw alreadyResolved(id)
            val reservation = reservations.find(item.reservationId)
                ?: throw StayGateException(ErrorCode.RESERVATION_NOT_FOUND, "예약이 없습니다 reservationId=${item.reservationId}")
            // 항목이 OPEN인데 예약이 이미 PENDING_REVIEW가 아니면(같은 트랜잭션 스냅샷에서) 처리할 수 없다 → abort
            val changed = change(reservation, now)
                ?: throw StayGateException(ErrorCode.INVALID_TRANSITION, "${reservation.status} 예약은 $action 할 수 없습니다 reservationId=${reservation.reservationId}")
            ReviewActionResult(entry(resolved, changed), ReservationSummary.of(changed))
        }.also {
            outcome(action, "ok")
            meterRegistry.counter("staygate.review.resolved", "type", it.item.type.name, "resolution", resolution.name).increment()
            log.info("리뷰 처리 action={} id={} reservationId={} 결과={}", action, id, it.reservation.reservationId, it.reservation.status)
        }
    } catch (e: StayGateException) {
        outcome(action, e.code.name.lowercase())
        log.info("리뷰 처리 거절 action={} id={} code={}", action, id, e.code)
        throw e
    }

    private fun outcome(action: String, outcome: String) =
        meterRegistry.counter("staygate.admin.actions", "action", "review_$action", "outcome", outcome).increment()

    private fun alreadyResolved(id: String) = StayGateException(ErrorCode.REVIEW_ALREADY_RESOLVED, "이미 처리된 리뷰 항목입니다 id=$id")

    private fun entry(item: ReviewItem, reservation: Reservation?) = ReviewEntry(
        item.id, item.type, item.status, item.resolution, item.detail, item.createdAt, item.resolvedAt, reservation?.let(ReservationSummary::of),
    )

    private companion object {
        const val MAX_LIMIT = 500
        val ACKNOWLEDGEABLE = setOf(ReviewType.PRICE_MISMATCH, ReviewType.ROOM_ASSIGNMENT_FAILED, ReviewType.DOORLOCK_REVOKE_UNCONFIRMED)
        val log = LoggerFactory.getLogger(ReviewQueueService::class.java)
    }
}

/** 운영자 리뷰 큐 API (PLAN 5.8). 인증은 AdminTokenFilter(`/admin` 아래 전체)가 맡는다. */
@RestController
@RequestMapping("/admin/review-queue")
class ReviewQueueController(private val service: ReviewQueueService) {

    @GetMapping
    fun list(
        @RequestParam(required = false) status: ReviewStatus?,
        @RequestParam(required = false) type: ReviewType?,
        @RequestParam(defaultValue = "100") limit: Int,
    ): ReviewList = service.list(status, type, limit)

    @PostMapping("/{id}/accept")
    fun accept(@PathVariable id: String): ReviewActionResult = service.accept(id)

    @PostMapping("/{id}/reject")
    fun reject(@PathVariable id: String): ReviewActionResult = service.reject(id)

    @PostMapping("/{id}/acknowledge")
    fun acknowledge(@PathVariable id: String): ReviewActionResult = service.acknowledge(id)
}
