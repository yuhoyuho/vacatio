package com.yuhoyuho.staygate.core.room

import com.yuhoyuho.staygate.core.reservation.HoldCommand
import com.yuhoyuho.staygate.core.reservation.HoldService
import com.yuhoyuho.staygate.core.reservation.ReservationStatus
import com.yuhoyuho.staygate.core.reservation.TransitionService
import com.yuhoyuho.staygate.core.review.ReviewItem
import com.yuhoyuho.staygate.core.support.Concurrency
import com.yuhoyuho.staygate.core.support.Fixtures
import com.yuhoyuho.staygate.core.support.IntegrationTest
import com.yuhoyuho.staygate.core.support.IntegrationTestBase
import com.yuhoyuho.staygate.core.support.Stress
import io.micrometer.core.instrument.MeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory
import org.springframework.beans.factory.annotation.Autowired
import java.time.LocalDate

/**
 * 배정 워커가 여러 개(다중 인스턴스) 동시에 돌 때 (ADR 0013-3). 같은 객실을 고르면 RoomNight unique 충돌로 한쪽이 지고
 * 다음 후보 객실로 다시 시도한다. 같은 예약은 상태 조건부 전이로 한 번만 배정된다.
 */
@IntegrationTest
class RoomAssignmentConcurrencyTest(
    @Autowired private val holds: HoldService,
    @Autowired private val transitions: TransitionService,
    @Autowired private val worker: RoomAssignmentWorker,
    @Autowired private val service: RoomAssignmentService,
    @Autowired private val meterRegistry: MeterRegistry,
    @Autowired private val fx: Fixtures,
) : IntegrationTestBase() {

    private val dec1 = LocalDate.of(2026, 12, 1)

    @TestFactory
    fun `워커 네 개가 동시에 배정해도 같은 객실 같은 날짜는 한 예약뿐이고 모든 예약이 배정된다`(): List<DynamicTest> =
        Stress.repeated("동시 배정", ::데이터와_시계_초기화) {
            val n = 20
            fx.room("rt-1", dec1, days = 3, total = n)
            fx.rooms("rt-1", count = n)
            repeat(n) { i ->
                val quote = fx.quote("rt-1", dec1, dec1.plusDays(1L + i % 3))
                transitions.confirm(holds.hold(HoldCommand("c1", "k$i", quote.quoteId)).body.reservationId)
            }

            val assigned = Concurrency.run(tasks = 4, threads = 4) { worker.runOnce() }

            val reservations = fx.reservations()
            val nights = mongoTemplate.findAll(RoomNight::class.java)
            println("동시 배정: 워커별 배정 수 $assigned, RoomNight ${nights.size}")
            assertThat(assigned.sum()).isEqualTo(n)
            assertThat(reservations).allSatisfy({ assertThat(it.status).isEqualTo(ReservationStatus.ASSIGNED) })
            assertThat(reservations.map { it.roomId }).doesNotHaveDuplicates() // 모두 같은 날 체크인 → 객실이 모두 달라야 한다
            assertThat(nights.map { it.roomId to it.date }).doesNotHaveDuplicates()
            assertThat(nights).hasSize(reservations.sumOf { it.nights.size })
            assertThat(mongoTemplate.findAll(ReviewItem::class.java)).isEmpty()
        }

    @TestFactory
    fun `워커 네 개가 서로 다른 예약을 동시에 같은 첫 객실에 배정하려 해도 진 쪽이 다시 골라 모두 배정된다`(): List<DynamicTest> =
        Stress.repeated("같은 객실 경합", ::데이터와_시계_초기화) {
            val n = 20
            fx.room("rt-1", dec1, days = 2, total = n)
            fx.rooms("rt-1", count = n)
            val ids = (0 until n).map { i ->
                transitions.confirm(holds.hold(HoldCommand("c1", "k$i", fx.quote("rt-1", dec1, dec1.plusDays(2)).quoteId)).body.reservationId).reservationId
            }
            val retriesBefore = meterRegistry.find("staygate.room.assignment").tag("outcome", "conflict_retry").counter()?.count() ?: 0.0

            // 워커(인스턴스) 4개가 각자 다른 예약 5건씩 처리한다 → 매 순간 서로 다른 예약 4건이 같은 빈 객실을 노린다
            val outcomes = Concurrency.run(tasks = 4, threads = 4) { w -> ids.filterIndexed { i, _ -> i % 4 == w }.map { service.assign(it, dec1, clock.instant()) } }.flatten()

            val retries = (meterRegistry.find("staygate.room.assignment").tag("outcome", "conflict_retry").counter()?.count() ?: 0.0) - retriesBefore
            val nights = mongoTemplate.findAll(RoomNight::class.java)
            val txRetries = meterRegistry.find("staygate.tx.retries").tag("operation", "assign-room").counter()?.count() ?: 0.0
            println("같은 객실 경합: 충돌 후 재선택 ${retries.toInt()}회, 트랜잭션 재시도 누적 ${txRetries.toInt()}회, 결과 ${outcomes.groupingBy { it::class.simpleName }.eachCount()}")
            assertThat(outcomes).allSatisfy({ assertThat(it).isInstanceOf(AssignmentOutcome.Assigned::class.java) })
            assertThat(fx.reservations().map { it.roomId }).doesNotHaveDuplicates()
            assertThat(nights.map { it.roomId to it.date }).doesNotHaveDuplicates().hasSize(n * 2)
        }
}
