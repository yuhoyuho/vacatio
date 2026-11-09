package com.yuhoyuho.staygate.core.reservation

import com.yuhoyuho.staygate.core.common.error.ErrorCode
import com.yuhoyuho.staygate.core.common.error.StayGateException
import com.yuhoyuho.staygate.core.common.time.nowMillis
import com.yuhoyuho.staygate.core.common.tx.TxRunner
import com.yuhoyuho.staygate.core.inventory.InventoryOperations
import com.yuhoyuho.staygate.core.inventory.LedgerTransition
import com.yuhoyuho.staygate.core.inventory.StayDates
import com.yuhoyuho.staygate.core.outbox.OutboxWriter
import io.micrometer.core.instrument.MeterRegistry
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.data.domain.Sort
import org.springframework.data.mongodb.core.FindAndModifyOptions
import org.springframework.data.mongodb.core.MongoTemplate
import org.springframework.data.mongodb.core.query.Criteria
import org.springframework.data.mongodb.core.query.Query
import org.springframework.data.mongodb.core.query.Update
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import java.time.Clock
import java.time.Instant

/** PLAN 5.2 상태 머신 허용표. 서비스의 조건부 갱신이 이 표의 일부를 구현한다. */
object ReservationTransitions {
    private val table: Map<ReservationStatus, Set<ReservationStatus>> = mapOf(
        ReservationStatus.HOLD to setOf(ReservationStatus.CONFIRMED, ReservationStatus.EXPIRED, ReservationStatus.CANCELLED),
        ReservationStatus.CONFIRMED to setOf(ReservationStatus.ASSIGNED, ReservationStatus.CANCELLED),
        ReservationStatus.ASSIGNED to setOf(ReservationStatus.CHECKED_IN, ReservationStatus.CANCELLED),
        ReservationStatus.CHECKED_IN to setOf(ReservationStatus.CHECKED_OUT),
        ReservationStatus.RECEIVED to setOf(ReservationStatus.CONFIRMED, ReservationStatus.PENDING_REVIEW),
        ReservationStatus.PENDING_REVIEW to setOf(ReservationStatus.CONFIRMED, ReservationStatus.REJECTING),
        ReservationStatus.REJECTING to setOf(ReservationStatus.REJECTED),
    )

    fun allowed(from: ReservationStatus, to: ReservationStatus): Boolean = to in table[from].orEmpty()
}

/**
 * 확정·취소·만료 (PLAN 5.2, 구현 명세 5.3).
 * 모든 전이 = 한 트랜잭션에서 "현재 상태 조건부 갱신 → 성공했을 때만 숙박일마다 재고 이동·원장·Outbox".
 * 조건이 맞지 않으면(이미 다른 전이가 이김) 아무것도 하지 않는다 → 재고 반환은 정확히 한 번.
 * `now`는 테스트가 경합 조건을 만들 때만 넘긴다. 운영 호출은 Clock 값을 쓴다.
 */
@Service
class TransitionService(
    private val txRunner: TxRunner,
    private val mongoTemplate: MongoTemplate,
    private val inventory: InventoryOperations,
    private val outbox: OutboxWriter,
    private val reservations: ReservationStore,
    private val meterRegistry: MeterRegistry,
    private val clock: Clock,
) {

    /** `status == HOLD && expiresAt > now`일 때만 CONFIRMED. 이미 CONFIRMED면 현재 상태 그대로(no-op). */
    fun confirm(reservationId: String, now: Instant = clock.nowMillis()): ReservationResponse = txRunner.run("confirm") {
        val before = transition(
            reservationId,
            Criteria.where("status").`is`(ReservationStatus.HOLD).and("expiresAt").gt(now),
            ReservationStatus.CONFIRMED,
            now,
        )
        if (before == null) {
            val current = existing(reservationId)
            return@run when {
                current.status == ReservationStatus.CONFIRMED -> ReservationResponse.of(current)
                current.status == ReservationStatus.HOLD -> throw StayGateException(ErrorCode.HOLD_EXPIRED, "HOLD가 만료되었습니다 reservationId=$reservationId")
                else -> throw invalid(current, ReservationStatus.CONFIRMED)
            }
        }
        before.nightDates().forEach { inventory.confirm(before.roomTypeId, it, reservationId, now) }
        ReservationResponse.of(after(before, ReservationStatus.CONFIRMED, now))
    }

    /** HOLD·CONFIRMED에서 CANCELLED. 이전 상태에 따라 held 또는 confirmed를 반환한다. 이미 CANCELLED면 no-op. */
    fun cancel(reservationId: String, now: Instant = clock.nowMillis()): ReservationResponse = txRunner.run("cancel") {
        val before = transition(
            reservationId,
            Criteria.where("status").`in`(ReservationStatus.HOLD, ReservationStatus.CONFIRMED),
            ReservationStatus.CANCELLED,
            now,
        )
        if (before == null) {
            val current = existing(reservationId)
            if (current.status == ReservationStatus.CANCELLED) return@run ReservationResponse.of(current)
            throw invalid(current, ReservationStatus.CANCELLED)
        }
        before.nightDates().forEach { night ->
            when (before.status) {
                ReservationStatus.HOLD -> inventory.releaseHeld(before.roomTypeId, night, reservationId, LedgerTransition.CANCEL, now)
                else -> inventory.releaseConfirmed(before.roomTypeId, night, reservationId, now)
            }
        }
        ReservationResponse.of(after(before, ReservationStatus.CANCELLED, now))
    }

    /** `status == HOLD && expiresAt <= now`일 때만 EXPIRED. 만료 워커가 건마다 부른다. 이미 다른 전이가 이겼으면 false. */
    fun expire(reservationId: String, now: Instant = clock.nowMillis()): Boolean = txRunner.run("expire") {
        val before = transition(
            reservationId,
            Criteria.where("status").`is`(ReservationStatus.HOLD).and("expiresAt").lte(now),
            ReservationStatus.EXPIRED,
            now,
        ) ?: return@run false
        before.nightDates().forEach { inventory.releaseHeld(before.roomTypeId, it, reservationId, LedgerTransition.EXPIRE, now) }
        after(before, ReservationStatus.EXPIRED, now)
        true
    }

    /** 조건부 전이. 성공하면 **전이 전** 문서를 돌려준다(취소 시 이전 상태로 반환 대상을 고르기 위해). */
    private fun transition(reservationId: String, condition: Criteria, to: ReservationStatus, now: Instant): Reservation? =
        mongoTemplate.findAndModify(
            Query(Criteria.where("_id").`is`(reservationId).andOperator(condition)),
            Update().set("status", to).set("updatedAt", now).inc("version", 1),
            FindAndModifyOptions.options().returnNew(false),
            Reservation::class.java,
        )

    private fun after(before: Reservation, to: ReservationStatus, now: Instant): Reservation {
        check(ReservationTransitions.allowed(before.status, to)) { "허용표에 없는 전이 ${before.status} → $to" }
        val after = before.copy(status = to, version = before.version + 1, updatedAt = now)
        outbox.reservation(after.reservationId, after.version, to.name, now)
        meterRegistry.counter("staygate.reservation.transitions", "from", before.status.name, "to", to.name).increment()
        return after
    }

    private fun existing(reservationId: String): Reservation = reservations.find(reservationId)
        ?: throw StayGateException(ErrorCode.RESERVATION_NOT_FOUND, "예약이 없습니다 reservationId=$reservationId")

    private fun invalid(current: Reservation, to: ReservationStatus) =
        StayGateException(ErrorCode.INVALID_TRANSITION, "${current.status} 예약은 $to(으)로 바꿀 수 없습니다 reservationId=${current.reservationId}")

    private fun Reservation.nightDates() = nights.map(StayDates::parse)
}

/**
 * HOLD 만료 워커 (PLAN 5.2). TTL 인덱스는 문서를 지울 뿐이고 즉시성도 없으므로 쓰지 않는다.
 * `status == HOLD && expiresAt <= now`를 expiresAt 순으로 최대 [batchSize]건 읽어 **건마다 별도 트랜잭션**으로 만료한다.
 * 한 건의 실패가 다른 건을 막지 않는다. 테스트는 스케줄러를 끄고 [runOnce]를 직접 부른다.
 */
@Component
class ExpiryWorker(
    private val mongoTemplate: MongoTemplate,
    private val transitions: TransitionService,
    private val meterRegistry: MeterRegistry,
    private val clock: Clock,
    @Value("\${staygate.expiry.batch-size:100}") private val batchSize: Int,
) {

    @Scheduled(fixedDelayString = "\${staygate.expiry.interval:1s}")
    fun scheduled() {
        runOnce()
    }

    fun runOnce(): Int {
        val now = clock.nowMillis()
        val due = mongoTemplate.find(
            Query(Criteria.where("status").`is`(ReservationStatus.HOLD).and("expiresAt").lte(now))
                .with(Sort.by("expiresAt")).limit(batchSize),
            Reservation::class.java,
        )
        var expired = 0
        due.forEach { reservation ->
            try {
                if (transitions.expire(reservation.reservationId, now)) expired++
            } catch (e: Exception) {
                log.error("HOLD 만료 실패 reservationId={}", reservation.reservationId, e)
            }
        }
        if (expired > 0) meterRegistry.counter("staygate.hold.expired").increment(expired.toDouble())
        return expired
    }

    private companion object {
        val log = LoggerFactory.getLogger(ExpiryWorker::class.java)
    }
}
