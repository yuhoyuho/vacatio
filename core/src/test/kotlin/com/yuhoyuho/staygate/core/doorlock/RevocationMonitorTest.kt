package com.yuhoyuho.staygate.core.doorlock

import com.yuhoyuho.staygate.contracts.doorlock.DoorlockApiPaths
import com.yuhoyuho.staygate.core.delivery.DeliveryWorker
import com.yuhoyuho.staygate.core.outbox.OutboxDispatcher
import com.yuhoyuho.staygate.core.reservation.HoldCommand
import com.yuhoyuho.staygate.core.reservation.HoldService
import com.yuhoyuho.staygate.core.reservation.TransitionService
import com.yuhoyuho.staygate.core.common.tx.TxRunner
import com.yuhoyuho.staygate.core.review.ReviewItem
import com.yuhoyuho.staygate.core.review.ReviewItemStore
import com.yuhoyuho.staygate.core.review.ReviewQueueService
import com.yuhoyuho.staygate.core.review.ReviewResolution
import com.yuhoyuho.staygate.core.review.ReviewStatus
import com.yuhoyuho.staygate.core.review.ReviewType
import com.yuhoyuho.staygate.core.room.RoomAssignmentWorker
import com.yuhoyuho.staygate.core.support.DoorlockDeliveryTest
import com.yuhoyuho.staygate.core.support.DoorlockSimulator
import com.yuhoyuho.staygate.core.support.Fixtures
import com.yuhoyuho.staygate.core.support.IntegrationTestBase
import io.micrometer.core.instrument.MeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import java.time.Duration
import java.time.Instant
import java.time.LocalDate

/**
 * 취소·체크아웃 후 회수 확인 지연 (PLAN 5.5, ADR 0013-10, 구현 명세 5.4).
 * - 회수를 요청한 지 2분이 지나도 도어락 확인이 없으면 경보(지표 + WARN)
 * - 15분이 지나도 없으면 운영자 수동 처리 큐(DOORLOCK_REVOKE_UNCONFIRMED) — 현장 조치
 * - 나중에 확인되면 항목을 CONFIRMED_LATE로 자동 해소
 * 시간은 MutableClock으로 옮긴다 (실제 대기 없음).
 */
@DoorlockDeliveryTest
class RevocationMonitorTest(
    @Autowired private val holds: HoldService,
    @Autowired private val transitions: TransitionService,
    @Autowired private val rooms: RoomAssignmentWorker,
    @Autowired private val dispatcher: OutboxDispatcher,
    @Autowired private val worker: DeliveryWorker,
    @Autowired private val monitor: RevocationMonitor,
    @Autowired private val reviewQueue: ReviewQueueService,
    @Autowired private val doorlock: DoorlockSimulator,
    @Autowired private val meterRegistry: MeterRegistry,
    @Autowired private val txRunner: TxRunner,
    @Autowired private val reviewStore: ReviewItemStore,
    @Autowired private val fx: Fixtures,
) : IntegrationTestBase() {

    private val dec1 = LocalDate.of(2026, 12, 1)

    @BeforeEach
    fun 도어락_초기화() {
        doorlock.reset()
    }

    /** 배정 → 도어락 반영 → 도어락 전면 장애 → 취소(회수 요청). 예약 id. */
    private fun revokeWhileDoorlockDown(): String {
        fx.room("rt-1", dec1, days = 2, total = 1)
        fx.rooms("rt-1", count = 1)
        val id = holds.hold(HoldCommand("c1", "k1", fx.quote("rt-1", dec1, dec1.plusDays(2)).quoteId)).body.reservationId
        transitions.confirm(id)
        rooms.runOnce()
        deliver()
        doorlock.faults("""{"outage":true}""")
        transitions.cancel(id)
        deliver() // 회수 전송 실패
        return id
    }

    private fun deliver() {
        dispatcher.runOnce()
        worker.runOnce(DoorlockApiPaths.DESTINATION)
    }

    private fun gauge(age: String) = meterRegistry.find("staygate.doorlock.revoke.unconfirmed").tag("age", age).gauges().sumOf { it.value() }

    private fun reviews() = mongoTemplate.findAll(ReviewItem::class.java)

    @Test
    fun `회수 확인이 2분을 넘으면 경보 지표를 올리고 그 전에는 올리지 않는다`() {
        revokeWhileDoorlockDown()

        clock.advance(Duration.ofSeconds(119))
        assertThat(monitor.runOnce().overAlert).isZero()
        assertThat(gauge("over_2m")).isZero()

        clock.advance(Duration.ofSeconds(2))
        val report = monitor.runOnce()

        assertThat(report.unconfirmed).isEqualTo(1)
        assertThat(report.overAlert).isEqualTo(1)
        assertThat(report.overQueue).isZero()
        assertThat(gauge("over_2m")).isEqualTo(1.0)
        assertThat(reviews()).isEmpty()
    }

    @Test
    fun `15분을 넘으면 수동 처리 큐에 한 번만 등록하고 늦게라도 확인되면 자동으로 닫는다`() {
        val id = revokeWhileDoorlockDown()

        clock.advance(Duration.ofMinutes(15).plusSeconds(1))
        monitor.runOnce()
        monitor.runOnce() // 다시 돌아도 하나

        assertThat(reviews()).singleElement().satisfies({
            assertThat(it.type).isEqualTo(ReviewType.DOORLOCK_REVOKE_UNCONFIRMED)
            assertThat(it.reservationId).isEqualTo(id)
            assertThat(it.status).isEqualTo(ReviewStatus.OPEN)
        })
        assertThat(gauge("over_15m")).isEqualTo(1.0)

        doorlock.clearFaults()
        clock.advance(Duration.ofMinutes(1))
        deliver() // 회수 반영 확인 → revokeConfirmedAt
        val report = monitor.runOnce()

        assertThat(report.unconfirmed).isZero()
        assertThat(report.resolvedLate).isEqualTo(1)
        assertThat(reviews()).singleElement().satisfies({
            assertThat(it.status).isEqualTo(ReviewStatus.RESOLVED)
            assertThat(it.resolution).isEqualTo(ReviewResolution.CONFIRMED_LATE)
        })
        assertThat(gauge("over_2m")).isZero()
        assertThat(gauge("over_15m")).isZero()
    }

    @Test
    fun `운영자가 현장 조치 후 회수 미확인 항목을 확인 처리하면 같은 예약은 다시 등록하지 않는다`() {
        revokeWhileDoorlockDown()
        clock.advance(Duration.ofMinutes(16))
        monitor.runOnce()

        val result = reviewQueue.acknowledge(reviews().single().id)

        assertThat(result.item.status).isEqualTo(ReviewStatus.RESOLVED)
        assertThat(result.item.resolution).isEqualTo(ReviewResolution.ACKNOWLEDGED)
        // 운영자가 현장 조치를 마쳤으므로 같은 예약은 다시 등록하지 않는다 (코드 리뷰: 다시 열면 acknowledge가 쓸모없다).
        // 경보 지표는 도어락이 회수를 확인할 때까지 계속 센다
        clock.advance(Duration.ofMinutes(5))
        val report = monitor.runOnce()
        assertThat(reviews()).singleElement().satisfies({ assertThat(it.status).isEqualTo(ReviewStatus.RESOLVED) })
        assertThat(report.queued).isZero()
        assertThat(report.overAlert).isEqualTo(1)
    }

    @Test
    fun `도어락 연동이 꺼져 있으면 회수 감시를 하지 않는다`() {
        revokeWhileDoorlockDown()
        clock.advance(Duration.ofMinutes(16))
        val disabled = RevocationMonitor(
            mongoTemplate, txRunner, reviewStore, clock, meterRegistry, DoorlockProperties(enabled = false),
            alertAfter = Duration.ofMinutes(2), queueAfter = Duration.ofMinutes(15),
        )

        assertThat(disabled.runOnce()).isEqualTo(RevocationReport(0, 0, 0, 0, 0, 0))
        assertThat(reviews()).isEmpty()
    }

    @Test
    fun `유효기간이 이미 끝난 권한의 미확인 회수도 세고 따로 구분한다`() {
        revokeWhileDoorlockDown()
        clock.setTo(Instant.parse("2026-12-03T03:00:00Z")) // validUntil 12/3 02:00Z 지남

        val report = monitor.runOnce()

        assertThat(report.overAlert).isEqualTo(1)
        assertThat(report.expired).isEqualTo(1)
    }
}
