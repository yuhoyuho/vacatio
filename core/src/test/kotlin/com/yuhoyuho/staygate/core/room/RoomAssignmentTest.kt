package com.yuhoyuho.staygate.core.room

import com.yuhoyuho.staygate.core.common.error.ErrorCode
import com.yuhoyuho.staygate.core.common.error.StayGateException
import com.yuhoyuho.staygate.core.common.time.PROPERTY_ZONE
import com.yuhoyuho.staygate.core.outbox.AggregateType
import com.yuhoyuho.staygate.core.reservation.HoldCommand
import com.yuhoyuho.staygate.core.reservation.HoldService
import com.yuhoyuho.staygate.core.reservation.Reservation
import com.yuhoyuho.staygate.core.reservation.ReservationStatus
import com.yuhoyuho.staygate.core.reservation.TransitionService
import com.yuhoyuho.staygate.core.review.ReviewItem
import com.yuhoyuho.staygate.core.review.ReviewQueueService
import com.yuhoyuho.staygate.core.review.ReviewResolution
import com.yuhoyuho.staygate.core.review.ReviewStatus
import com.yuhoyuho.staygate.core.review.ReviewType
import com.yuhoyuho.staygate.core.support.Fixtures
import com.yuhoyuho.staygate.core.support.IntegrationTest
import com.yuhoyuho.staygate.core.support.IntegrationTestBase
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import kotlin.random.Random

/**
 * 체크인 당일 객실 배정 (PLAN 5.5, ADR 0013-1·2·3·11, 구현 명세 4절).
 * 기본 시계는 2026-12-01 12:00 KST다. 판정은 예약·RoomNight·원장·리뷰 항목을 DB에서 직접 읽어서 한다.
 */
@IntegrationTest
class RoomAssignmentTest(
    @Autowired private val holds: HoldService,
    @Autowired private val transitions: TransitionService,
    @Autowired private val worker: RoomAssignmentWorker,
    @Autowired private val assignment: RoomAssignmentService,
    @Autowired private val reviewQueue: ReviewQueueService,
    @Autowired private val fx: Fixtures,
) : IntegrationTestBase() {

    private val dec1 = LocalDate.of(2026, 12, 1)

    private fun kst(date: LocalDate, hour: Int, minute: Int, second: Int = 0): Instant =
        date.atTime(hour, minute, second).atZone(PROPERTY_ZONE).toInstant()

    private fun held(checkIn: LocalDate, nights: Long): String =
        holds.hold(HoldCommand("c1", UUID.randomUUID().toString(), fx.quote("rt-1", checkIn, checkIn.plusDays(nights)).quoteId)).body.reservationId

    private fun confirmed(checkIn: LocalDate, nights: Long): String = held(checkIn, nights).also { transitions.confirm(it) }

    private fun reservation(id: String): Reservation = mongoTemplate.findById(id, Reservation::class.java)!!

    private fun roomNights(): List<RoomNight> = mongoTemplate.findAll(RoomNight::class.java)

    private fun reviews(): List<ReviewItem> = mongoTemplate.findAll(ReviewItem::class.java)

    @Test
    fun `체크인 당일 확정 예약을 남은 숙박일 전부가 빈 객실 중 번호가 가장 작은 객실에 배정한다`() {
        fx.room("rt-1", dec1, days = 5, total = 3)
        fx.rooms("rt-1", count = 3)
        val id = confirmed(dec1, nights = 2)
        val ledger = fx.ledger("rt-1").size

        assertThat(worker.runOnce()).isEqualTo(1)

        val r = reservation(id)
        assertThat(r.status).isEqualTo(ReservationStatus.ASSIGNED)
        assertThat(r.roomId).isEqualTo("rt-1-01")
        assertThat(r.assignedNights).containsExactly("2026-12-01", "2026-12-02")
        assertThat(r.assignedAt).isEqualTo(clock.instant())
        assertThat(roomNights().map { Triple(it.roomId, it.date, it.reservationId) })
            .containsExactlyInAnyOrder(Triple("rt-1-01", "2026-12-01", id), Triple("rt-1-01", "2026-12-02", id))
        // 배정은 재고 수량을 바꾸지 않는다 → 원장 그대로 (PLAN 7절)
        assertThat(fx.ledger("rt-1")).hasSize(ledger)
        // 같은 트랜잭션에 권한 발급 이벤트(CREDENTIAL)도 남는다 (Q4) → 예약 이벤트만 본다
        assertThat(fx.outbox().last { it.aggregateType == AggregateType.RESERVATION }).satisfies({
            assertThat(it.aggregateKey).isEqualTo(id)
            assertThat(it.type).isEqualTo("ASSIGNED")
            assertThat(it.aggregateVersion).isEqualTo(r.version)
        })
    }

    @Test
    fun `00시 05분 전에는 오늘 체크인 예약을 배정하지 않고 05분부터 배정한다`() {
        fx.room("rt-1", dec1, days = 2, total = 1)
        fx.rooms("rt-1", count = 1)
        clock.setTo(kst(dec1, 0, 4, 59))
        val id = confirmed(dec1, nights = 1)

        assertThat(worker.runOnce()).isZero()
        assertThat(reservation(id).status).isEqualTo(ReservationStatus.CONFIRMED)

        clock.setTo(kst(dec1, 0, 5))
        assertThat(worker.runOnce()).isEqualTo(1)
        assertThat(reservation(id).status).isEqualTo(ReservationStatus.ASSIGNED)
    }

    @Test
    fun `미래 체크인과 확정 전 HOLD와 이미 끝난 숙박은 배정하지 않는다`() {
        fx.room("rt-1", dec1.minusDays(1), days = 4, total = 3)
        fx.rooms("rt-1", count = 3)
        val future = confirmed(dec1.plusDays(1), nights = 1)
        val hold = held(dec1, nights = 1)
        val ended = confirmed(dec1.minusDays(1), nights = 1)

        assertThat(worker.runOnce()).isZero()

        assertThat(listOf(future, hold, ended).map { reservation(it).status })
            .containsExactly(ReservationStatus.CONFIRMED, ReservationStatus.HOLD, ReservationStatus.CONFIRMED)
        assertThat(roomNights()).isEmpty()
    }

    @Test
    fun `체크인이 지난 밀린 예약은 오늘부터 남은 숙박일만 배정한다`() {
        fx.room("rt-1", dec1, days = 3, total = 1)
        fx.rooms("rt-1", count = 1)
        val id = confirmed(dec1, nights = 3)
        clock.setTo(kst(dec1.plusDays(1), 9, 0))

        assertThat(worker.runOnce()).isEqualTo(1)

        assertThat(reservation(id).assignedNights).containsExactly("2026-12-02", "2026-12-03")
        assertThat(roomNights().map { it.date }).containsExactlyInAnyOrder("2026-12-02", "2026-12-03")
    }

    @Test
    fun `남은 숙박일 중 하루라도 다른 예약이 쓰는 객실은 건너뛰고 비면 다시 쓴다`() {
        fx.room("rt-1", dec1, days = 4, total = 2)
        fx.rooms("rt-1", count = 2)
        val a = confirmed(dec1, nights = 3)
        val b = confirmed(dec1.plusDays(1), nights = 1)
        val c = confirmed(dec1.plusDays(3), nights = 1)

        listOf(0L, 1L, 3L).forEach { offset ->
            clock.setTo(kst(dec1.plusDays(offset), 0, 5))
            worker.runOnce()
        }

        assertThat(listOf(a, b, c).map { reservation(it).roomId }).containsExactly("rt-1-01", "rt-1-02", "rt-1-01")
    }

    @Test
    fun `판매 수가 객실 수 이하이면 여러 날 체크인 순 배정이 한 번도 실패하지 않는다`() {
        val rooms = 4
        val days = 10
        fx.room("rt-1", dec1, days = days, total = rooms)
        fx.rooms("rt-1", count = rooms)
        val random = Random(42)
        val cancelled = mutableSetOf<String>()
        var soldOut = 0
        // 1~3박을 무작위로 섞어 판다. 재고가 날짜마다 객실 수를 넘지 않게 막는다 (Phase 1 보장)
        repeat(300) {
            val nights = random.nextLong(1, 4)
            val checkIn = dec1.plusDays(random.nextLong(0, days - nights + 1))
            try {
                val id = confirmed(checkIn, nights)
                if (random.nextInt(5) == 0) cancelled += transitions.cancel(id).reservationId // 빈칸을 만든다
            } catch (e: StayGateException) {
                check(e.code == ErrorCode.SOLD_OUT) { "예상하지 못한 오류 ${e.code}" }
                soldOut++
            }
        }

        (0L until days).forEach { offset ->
            clock.setTo(kst(dec1.plusDays(offset), 0, 5))
            worker.runOnce()
        }

        val active = fx.reservations().filterNot { it.reservationId in cancelled }
        println("배정 시뮬레이션: 예약 ${active.size} (취소 ${cancelled.size}, 매진 $soldOut), RoomNight ${roomNights().size}")
        assertThat(active).isNotEmpty().allSatisfy({ assertThat(it.status).isEqualTo(ReservationStatus.ASSIGNED) })
        assertThat(reviews()).isEmpty()
        val nights = roomNights()
        assertThat(nights.map { it.roomId to it.date }).doesNotHaveDuplicates()
        active.forEach { r ->
            assertThat(nights.filter { it.reservationId == r.reservationId }.map { it.roomId to it.date })
                .containsExactlyInAnyOrderElementsOf(r.nights.map { r.roomId!! to it })
        }
    }

    @Test
    fun `배정 실패 중인 확정 예약을 취소하면 열린 배정 실패 항목도 닫는다`() {
        fx.room("rt-1", dec1, days = 1, total = 1)
        val id = confirmed(dec1, 1) // 객실 0개 → 배정 실패
        worker.runOnce()
        assertThat(reviews().single().status).isEqualTo(ReviewStatus.OPEN)

        transitions.cancel(id)

        assertThat(reviews()).singleElement().satisfies({
            assertThat(it.status).isEqualTo(ReviewStatus.RESOLVED)
            assertThat(it.resolution).isEqualTo(ReviewResolution.RESERVATION_ENDED)
        })
    }

    @Test
    fun `배정 실패 항목을 운영자가 확인 처리하면 같은 예약은 다시 등록하지 않는다`() {
        fx.room("rt-1", dec1, days = 1, total = 1)
        confirmed(dec1, 1)
        worker.runOnce()
        reviewQueue.acknowledge(reviews().single().id)

        clock.advance(java.time.Duration.ofMinutes(5))
        worker.runOnce()

        assertThat(reviews()).singleElement().satisfies({ assertThat(it.resolution).isEqualTo(ReviewResolution.ACKNOWLEDGED) })
    }

    @Test
    fun `배정할 수 없는 예약은 잠시 건너뛰어 배치 뒤쪽의 예약이 굶지 않는다`() {
        fx.room("rt-x", dec1, days = 1, total = 2) // 객실 없는 타입
        fx.room("rt-1", dec1, days = 1, total = 1)
        fx.rooms("rt-1", count = 1)
        val stuck = (1..2).map { holds.hold(HoldCommand("c1", "x$it", fx.quote("rt-x", dec1, dec1.plusDays(1)).quoteId)).body.reservationId.also { transitions.confirm(it) } }
        clock.advance(java.time.Duration.ofSeconds(1)) // createdAt 순서: 막힌 예약이 앞
        val waiting = confirmed(dec1, 1)
        val small = RoomAssignmentWorker(mongoTemplate, assignment, clock, batchSize = 2, failureBackoff = java.time.Duration.ofMinutes(1))

        assertThat(small.runOnce()).isZero() // 앞의 2건이 배치를 채우고 실패
        assertThat(small.runOnce()).isEqualTo(1) // 실패한 2건은 1분 동안 빠진다

        assertThat(reservation(waiting).status).isEqualTo(ReservationStatus.ASSIGNED)
        assertThat(stuck.map { reservation(it).status }).containsOnly(ReservationStatus.CONFIRMED)
    }

    @Test
    fun `객실이 재고보다 적으면 배정 실패를 리뷰 항목으로 남기고 객실이 생기면 배정하며 항목을 닫는다`() {
        fx.room("rt-1", dec1, days = 1, total = 2)
        fx.rooms("rt-1", count = 1)
        val ids = listOf(confirmed(dec1, 1), confirmed(dec1, 1))

        assertThat(worker.runOnce()).isEqualTo(1)
        clock.advance(java.time.Duration.ofMinutes(1)) // 실패한 예약은 재시도 지연(1분) 뒤 다시 시도한다
        worker.runOnce() // 다시 실패해도 항목을 또 만들지 않는다

        val waiting = ids.single { reservation(it).status == ReservationStatus.CONFIRMED }
        assertThat(reviews()).singleElement().satisfies({
            assertThat(it.type).isEqualTo(ReviewType.ROOM_ASSIGNMENT_FAILED)
            assertThat(it.reservationId).isEqualTo(waiting)
            assertThat(it.status).isEqualTo(ReviewStatus.OPEN)
        })

        fx.rooms("rt-1", count = 1, startAt = 2)
        clock.advance(java.time.Duration.ofMinutes(1))
        assertThat(worker.runOnce()).isEqualTo(1)

        assertThat(reservation(waiting).roomId).isEqualTo("rt-1-02")
        assertThat(reviews()).singleElement().satisfies({
            assertThat(it.status).isEqualTo(ReviewStatus.RESOLVED)
            assertThat(it.resolution).isEqualTo(ReviewResolution.CONFIRMED_LATE)
        })
    }
}
