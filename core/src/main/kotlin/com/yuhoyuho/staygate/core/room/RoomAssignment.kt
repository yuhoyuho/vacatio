package com.yuhoyuho.staygate.core.room

import com.yuhoyuho.staygate.core.common.error.ErrorCode
import com.yuhoyuho.staygate.core.common.error.StayGateException
import com.yuhoyuho.staygate.core.common.time.PROPERTY_ZONE
import com.yuhoyuho.staygate.core.common.time.nowMillis
import com.yuhoyuho.staygate.core.common.tx.TxRunner
import com.yuhoyuho.staygate.core.credential.CredentialService
import com.yuhoyuho.staygate.core.inventory.StayDates
import com.yuhoyuho.staygate.core.reservation.Reservation
import com.yuhoyuho.staygate.core.reservation.ReservationStatus
import com.yuhoyuho.staygate.core.reservation.ReservationStore
import com.yuhoyuho.staygate.core.reservation.TransitionService
import com.yuhoyuho.staygate.core.review.ReviewItemStore
import com.yuhoyuho.staygate.core.review.ReviewResolution
import com.yuhoyuho.staygate.core.review.ReviewType
import io.micrometer.core.instrument.MeterRegistry
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.dao.DuplicateKeyException
import org.springframework.data.domain.Sort
import org.springframework.data.mongodb.core.MongoTemplate
import org.springframework.data.mongodb.core.query.Criteria
import org.springframework.data.mongodb.core.query.Query
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.time.LocalDate
import java.time.LocalTime

/** 예약 하나의 배정 결과. */
sealed interface AssignmentOutcome {
    data class Assigned(val roomId: String) : AssignmentOutcome

    /** 남은 숙박일 전부가 빈 객실이 없다 (배정 전제가 깨짐). */
    data object NoRoom : AssignmentOutcome

    /** 이미 다른 전이가 이겼거나(배정·취소) 남은 숙박일이 없다. */
    data object Skipped : AssignmentOutcome
}

/**
 * 객실 배정 1건 = 트랜잭션 1개 (ADR 0013-3, 구현 명세 4.1).
 * 예약 `CONFIRMED → ASSIGNED` 조건부 → 남은 숙박일마다 RoomNight 삽입 → 열린 배정 실패 항목 자동 해소.
 * 다른 워커가 같은 객실을 먼저 잡으면 RoomNight unique 충돌로 트랜잭션이 abort된다 → 그 객실을 빼고 새 트랜잭션으로 다시 고른다.
 * (커밋 전 충돌은 쓰기 충돌로 TxRunner가 트랜잭션 전체를 다시 실행하고, 그때 빈 객실을 다시 읽는다)
 */
@Service
class RoomAssignmentService(
    private val txRunner: TxRunner,
    private val reservations: ReservationStore,
    private val rooms: RoomStore,
    private val transitions: TransitionService,
    private val reviews: ReviewItemStore,
    private val meterRegistry: MeterRegistry,
    private val credentials: CredentialService,
) {

    fun assign(reservationId: String, today: LocalDate, now: Instant): AssignmentOutcome {
        val taken = mutableSetOf<String>()
        var contended = 0
        while (true) {
            var picked: String? = null
            val outcome = try {
                txRunner.run("assign-room") {
                    attempt(reservationId, StayDates.key(today), now, taken) { picked = it }
                }
            } catch (e: DuplicateKeyException) {
                val room = checkNotNull(picked) { "객실을 고르기 전에 unique 충돌이 났습니다 reservationId=$reservationId" }
                taken += room
                count("conflict_retry")
                continue
            } catch (e: StayGateException) {
                // 여러 워커가 같은 객실(가장 작은 번호)을 동시에 고르면 커밋 전 충돌이 TxRunner 재시도(3회)를 넘길 수 있다.
                // 매 라운드 적어도 한 쪽은 커밋하므로 새 트랜잭션에서 빈 객실을 다시 읽으면 끝난다 (상한을 넘으면 다음 회차로 미룸)
                if (e.code != ErrorCode.RETRY_LATER || ++contended > MAX_CONTENTION_ROUNDS) throw e
                count("contention_retry")
                continue
            }
            when (outcome) {
                is AssignmentOutcome.Assigned -> count("assigned")
                AssignmentOutcome.NoRoom -> recordFailure(reservationId, now).also { count("failed") }
                AssignmentOutcome.Skipped -> Unit
            }
            return outcome
        }
    }

    private fun attempt(reservationId: String, today: String, now: Instant, taken: Set<String>, pick: (String) -> Unit): AssignmentOutcome {
        val reservation = reservations.find(reservationId)
        if (reservation == null || reservation.status != ReservationStatus.CONFIRMED) return AssignmentOutcome.Skipped
        val nights = reservation.nights.filter { it >= today }
        if (nights.isEmpty()) return AssignmentOutcome.Skipped
        val occupied = rooms.occupied(reservation.roomTypeId, nights)
        val room = rooms.ofType(reservation.roomTypeId).firstOrNull { it.roomId !in occupied && it.roomId !in taken }
            ?: return AssignmentOutcome.NoRoom
        pick(room.roomId)
        val assigned = transitions.assignWithin(reservationId, room.roomId, nights, now) ?: return AssignmentOutcome.Skipped
        rooms.occupy(room, nights, reservationId, now)
        credentials.issueWithin(assigned, room, now) // 발급은 배정 시점 (D-6)
        reviews.resolveOpen(reservationId, ReviewType.ROOM_ASSIGNMENT_FAILED, ReviewResolution.CONFIRMED_LATE, now)
        return AssignmentOutcome.Assigned(room.roomId)
    }

    /** 배정 실패를 운영자 큐에 남긴다 (ADR 0013-11). 같은 예약의 열린 항목이 있으면 만들지 않는다. */
    private fun recordFailure(reservationId: String, now: Instant) {
        try {
            txRunner.run("assign-room-failed") {
                val reservation = reservations.find(reservationId) ?: return@run
                if (reservation.status != ReservationStatus.CONFIRMED) return@run
                if (reviews.findOpen(reservationId, ReviewType.ROOM_ASSIGNMENT_FAILED) != null) return@run
                // 운영자가 확인 처리한 예약은 다시 열지 않는다 (배정은 계속 다시 시도한다, 코드 리뷰)
                if (reviews.wasAcknowledged(reservationId, ReviewType.ROOM_ASSIGNMENT_FAILED)) return@run
                reviews.open(ReviewType.ROOM_ASSIGNMENT_FAILED, reservationId, reservation.channel, detail(reservation), now)
                log.warn("객실 배정 실패, 운영자 큐 등록 reservationId={} roomTypeId={} checkIn={}", reservationId, reservation.roomTypeId, reservation.checkIn)
            }
        } catch (e: DuplicateKeyException) {
            // 다른 워커가 같은 항목을 먼저 만들었다 (partial unique open_reservation_type)
        }
    }

    private fun detail(r: Reservation): String =
        "객실 타입 ${r.roomTypeId}에 ${r.checkIn}~${r.checkOut} 남은 숙박일 전부가 빈 객실이 없다 (객실 ${rooms.ofType(r.roomTypeId).size}개). 재고 total ≤ 객실 수 전제를 확인한다"

    private fun count(outcome: String) = meterRegistry.counter("staygate.room.assignment", "outcome", outcome).increment()

    private companion object {
        const val MAX_CONTENTION_ROUNDS = 10
        val log = LoggerFactory.getLogger(RoomAssignmentService::class.java)
    }
}

/**
 * 체크인 당일 배정 워커 (PLAN 5.5, ADR 0013-2). 오늘(숙소 시간대) 00:05 이후에만 오늘 체크인을 배정한다.
 * 00:05 첫 실행이 "00:05 배치"이고, 그 뒤 실행이 "당일 예약은 즉시"다. 밀린 예약(체크인이 지났는데 CONFIRMED)도 같은 순서로 처리한다.
 * 체크인 순 그리디(interval partitioning): 미래 선배정이 없으므로 재고 total ≤ 객실 수이면 실패하지 않는다.
 * 건마다 별도 트랜잭션이고 한 건의 실패가 다른 건을 막지 않는다. 테스트는 스케줄러를 끄고 [runOnce]를 직접 부른다.
 */
@Component
class RoomAssignmentWorker(
    private val mongoTemplate: MongoTemplate,
    private val service: RoomAssignmentService,
    private val clock: Clock,
    @Value("\${staygate.rooms.assign-batch-size:500}") private val batchSize: Int,
    @Value("\${staygate.rooms.assign-failure-backoff:1m}") private val failureBackoff: Duration = Duration.ofMinutes(1),
) {
    /**
     * 배정에 실패한(빈 객실 없음·오류) 예약 → 다시 시도할 시각. 실패한 예약이 체크인 순 배치의 앞자리를 계속 차지해
     * 뒤의 예약이 배정되지 않는 일을 막는다 (코드 리뷰, ExpiryWorker의 failure-backoff와 같은 방식). 단일 인스턴스 MVP라 메모리에 둔다.
     */
    private val retryAt = ConcurrentHashMap<String, Instant>()

    @Scheduled(fixedDelayString = "\${staygate.rooms.assign-interval:10s}")
    fun scheduled() {
        runOnce()
    }

    /** 배정한 예약 수. */
    fun runOnce(): Int {
        val now = clock.nowMillis()
        val local = now.atZone(PROPERTY_ZONE)
        val today = local.toLocalDate()
        // 00:05 전에는 어제까지 체크인한(밀린) 예약만 본다
        val lastCheckIn = if (local.toLocalTime() >= BATCH_TIME) today else today.minusDays(1)
        retryAt.entries.removeIf { !it.value.isAfter(now) }
        val due = mongoTemplate.find(
            Query(
                Criteria.where("status").`is`(ReservationStatus.CONFIRMED)
                    .and("checkIn").lte(StayDates.key(lastCheckIn))
                    .and("checkOut").gt(StayDates.key(today))
                    .apply { if (retryAt.isNotEmpty()) and("_id").nin(retryAt.keys) },
            ).with(Sort.by("checkIn", "createdAt", "_id")).limit(batchSize),
            Reservation::class.java,
        )
        var assigned = 0
        due.forEach { reservation ->
            val outcome = try {
                service.assign(reservation.reservationId, today, now)
            } catch (e: Exception) {
                log.error("객실 배정 중 오류, {} 뒤 다시 시도 reservationId={}", failureBackoff, reservation.reservationId, e)
                null
            }
            when (outcome) {
                is AssignmentOutcome.Assigned -> assigned++
                AssignmentOutcome.NoRoom, null -> retryAt[reservation.reservationId] = now.plus(failureBackoff)
                AssignmentOutcome.Skipped -> Unit
            }
        }
        return assigned
    }

    private companion object {
        val BATCH_TIME: LocalTime = LocalTime.of(0, 5)
        val log = LoggerFactory.getLogger(RoomAssignmentWorker::class.java)
    }
}
