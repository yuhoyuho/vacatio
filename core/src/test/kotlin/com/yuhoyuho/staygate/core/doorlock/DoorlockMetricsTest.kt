package com.yuhoyuho.staygate.core.doorlock

import com.yuhoyuho.staygate.contracts.doorlock.DoorlockApiPaths
import com.yuhoyuho.staygate.core.delivery.DeliveryGauges
import com.yuhoyuho.staygate.core.delivery.DeliveryWorker
import com.yuhoyuho.staygate.core.outbox.OutboxDispatcher
import com.yuhoyuho.staygate.core.reconciliation.DoorlockReconciler
import com.yuhoyuho.staygate.core.reconciliation.ReconciliationTrigger
import com.yuhoyuho.staygate.core.reservation.HoldCommand
import com.yuhoyuho.staygate.core.reservation.HoldService
import com.yuhoyuho.staygate.core.reservation.TransitionService
import com.yuhoyuho.staygate.core.room.RoomAssignmentWorker
import com.yuhoyuho.staygate.core.support.DoorlockDeliveryTest
import com.yuhoyuho.staygate.core.support.DoorlockSimulator
import com.yuhoyuho.staygate.core.support.Fixtures
import com.yuhoyuho.staygate.core.support.IntegrationTestBase
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.micrometer.metrics.test.autoconfigure.AutoConfigureMetrics
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import java.time.LocalDate

/**
 * Phase 4 지표 (구현 명세 10절 Q10): 배정 → 도어락 발급 → 취소 → 회수 흐름을 한 번 돌린 뒤 Prometheus 출력에 이름·태그가 있는지 본다.
 * Grafana Phase 4 대시보드(GrafanaPhase4DashboardTest)는 이 이름만 쓴다.
 */
@DoorlockDeliveryTest
@AutoConfigureMockMvc
@AutoConfigureMetrics
class DoorlockMetricsTest(
    @Autowired private val mockMvc: MockMvc,
    @Autowired private val holds: HoldService,
    @Autowired private val transitions: TransitionService,
    @Autowired private val rooms: RoomAssignmentWorker,
    @Autowired private val dispatcher: OutboxDispatcher,
    @Autowired private val worker: DeliveryWorker,
    @Autowired private val monitor: RevocationMonitor,
    @Autowired private val reconciler: DoorlockReconciler,
    @Autowired private val gauges: DeliveryGauges,
    @Autowired private val doorlock: DoorlockSimulator,
    @Autowired private val fx: Fixtures,
) : IntegrationTestBase() {

    private fun scrape(): String = mockMvc.get("/actuator/prometheus").andReturn().response.contentAsString

    private fun deliver() {
        dispatcher.runOnce()
        worker.runOnce(DoorlockApiPaths.DESTINATION)
    }

    @Test
    fun `배정·발급·회수·대사·회수 감시 지표를 도어락 태그와 함께 내보낸다`() {
        doorlock.reset()
        val dec1 = LocalDate.of(2026, 12, 1)
        fx.room("rt-1", dec1, days = 1, total = 1)
        fx.rooms("rt-1", count = 1)
        val id = holds.hold(HoldCommand("c1", "k1", fx.quote("rt-1", dec1, dec1.plusDays(1)).quoteId)).body.reservationId
        transitions.confirm(id)
        rooms.runOnce()
        deliver()
        transitions.cancel(id)
        deliver()
        monitor.runOnce()
        reconciler.runOnce(ReconciliationTrigger.MANUAL)
        gauges.refresh()

        val metrics = scrape()

        assertThat(metrics).containsPattern("""staygate_room_assignment_total\{[^}]*outcome="assigned"""")
        assertThat(metrics).containsPattern("""staygate_delivery_propagation_seconds_bucket\{[^}]*destination="doorlock"[^}]*le="300\.0"""")
        assertThat(metrics).containsPattern("""staygate_delivery_attempts_total\{[^}]*destination="doorlock"[^}]*outcome="applied"""")
        assertThat(metrics).containsPattern("""staygate_delivery_pending\{[^}]*destination="doorlock"""")
        assertThat(metrics).containsPattern("""staygate_delivery_dlq\{[^}]*destination="doorlock"""")
        assertThat(metrics).containsPattern("""staygate_doorlock_issue_confirmation_seconds_count""")
        assertThat(metrics).containsPattern("""staygate_doorlock_revoke_confirmation_seconds_bucket\{[^}]*le="120\.0"""")
        assertThat(metrics).containsPattern("""staygate_doorlock_revoke_unconfirmed\{[^}]*age="over_2m"[^}]*} 0\.0""")
        assertThat(metrics).containsPattern("""staygate_doorlock_revoke_unconfirmed\{[^}]*age="over_15m"""")
        assertThat(metrics).containsPattern("""staygate_reconciliation_mismatches\{[^}]*channel="doorlock"[^}]*kind="missing"""")
        assertThat(metrics).containsPattern("""staygate_review_open\{[^}]*type="DOORLOCK_REVOKE_UNCONFIRMED"""")
        assertThat(metrics).containsPattern("""staygate_review_open\{[^}]*type="ROOM_ASSIGNMENT_FAILED"""")
    }
}
