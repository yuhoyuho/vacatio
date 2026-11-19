package com.yuhoyuho.staygate.core.delivery

import com.yuhoyuho.staygate.core.outbox.DeliveryStatus
import com.yuhoyuho.staygate.core.outbox.OutboxDelivery
import com.yuhoyuho.staygate.core.outbox.OutboxDispatcher
import com.yuhoyuho.staygate.core.reconciliation.ChannelReconciler
import com.yuhoyuho.staygate.core.reconciliation.ReconciliationTrigger
import com.yuhoyuho.staygate.core.reservation.HoldCommand
import com.yuhoyuho.staygate.core.reservation.HoldService
import com.yuhoyuho.staygate.core.support.DeliveryTest
import com.yuhoyuho.staygate.core.support.DeliveryTestBase
import com.yuhoyuho.staygate.core.support.Fixtures
import io.micrometer.core.instrument.MeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.data.mongodb.core.query.Criteria
import org.springframework.data.mongodb.core.query.Query
import org.springframework.data.mongodb.core.query.Update
import java.time.Duration
import java.time.LocalDate
import java.util.concurrent.TimeUnit

/**
 * Phase 2 지표 (구현 명세 10절). Grafana 패널과 실험 리포트가 이 이름·태그를 쓴다 (GrafanaDashboardTest가 대시보드 쪽을 막는다).
 * 카운터는 다른 테스트와 같은 레지스트리를 쓰므로 증가량으로 본다.
 */
@DeliveryTest
class DeliveryMetricsTest(
    @Autowired private val worker: DeliveryWorker,
    @Autowired private val dispatcher: OutboxDispatcher,
    @Autowired private val reconciler: ChannelReconciler,
    @Autowired private val gauges: DeliveryGauges,
    @Autowired private val holds: HoldService,
    @Autowired private val meterRegistry: MeterRegistry,
    @Autowired private val fx: Fixtures,
) : DeliveryTestBase() {

    private val checkIn = LocalDate.of(2026, 12, 24)
    private var seq = 0

    private fun counter(name: String, vararg tags: String) = meterRegistry.find(name).tags(*tags).counter()?.count() ?: 0.0

    private fun gauge(name: String, vararg tags: String) = meterRegistry.find(name).tags(*tags).gauge()?.value()

    private fun holdOne() = holds.hold(HoldCommand("c1", "k-${seq++}", fx.quote("rt-1", checkIn, checkIn.plusDays(1)).quoteId))

    @Test
    fun `전달 결과는 대상·결과별로 세고 전파 지연은 대상별 히스토그램으로 남긴다`() {
        fx.room("rt-1", checkIn, days = 1, total = 5)
        val applied = counter("staygate.delivery.attempts", "destination", "naver", "outcome", "applied")
        val dispatched = counter("staygate.outbox.dispatched")
        val recorded = meterRegistry.find("staygate.delivery.propagation").tag("destination", "naver").timer()?.count() ?: 0L

        holdOne()
        dispatcher.runOnce()
        clock.advance(Duration.ofMillis(800)) // 이벤트 발생 뒤 0.8초에 반영된 것으로 본다
        worker.runOnce("naver")

        assertThat(counter("staygate.delivery.attempts", "destination", "naver", "outcome", "applied") - applied).isEqualTo(1.0)
        assertThat(counter("staygate.outbox.dispatched") - dispatched).isEqualTo(2.0) // 예약 1 + 재고 1
        val propagation = meterRegistry.find("staygate.delivery.propagation").tag("destination", "naver").timer()!!
        assertThat(propagation.count() - recorded).isEqualTo(1)
        assertThat(propagation.max(TimeUnit.MILLISECONDS)).isGreaterThanOrEqualTo(800.0)
        // p95용 버킷(publishPercentileHistogram)은 테스트 레지스트리가 Prometheus가 아니라 여기서 보이지 않는다.
        // 버킷 노출은 U9 실험에서 실제 Prometheus 수집으로 확인한다
    }

    @Test
    fun `전파 지연 히스토그램에 판정 기준 2초 경계가 있어 2초 미만 비율을 정확히 센다`() {
        // 기본 버킷 경계는 1.79초·2.15초라 p95가 그 사이면 2초 기준 통과 여부를 알 수 없다 (Phase 3 U0 재판정)
        fx.room("rt-1", checkIn, days = 1, total = 5)
        fun underTwoSeconds() = meterRegistry.find("staygate.delivery.propagation").tag("destination", "naver").timer()
            ?.takeSnapshot()?.histogramCounts()?.singleOrNull { it.bucket(TimeUnit.SECONDS) == 2.0 }?.count() ?: 0.0
        val before = underTwoSeconds()

        holdOne()
        dispatcher.runOnce()
        clock.advance(Duration.ofMillis(1900))
        worker.runOnce("naver")

        assertThat(underTwoSeconds() - before).isEqualTo(1.0)
    }

    @Test
    fun `전파 지연을 디스패치·작업 대기·전송·기록·배치 단계로 나눠 남긴다`() {
        fx.room("rt-1", checkIn, days = 1, total = 5)
        fun timer(name: String, vararg tags: String) = meterRegistry.find(name).tags(*tags).timer()
        fun count(name: String, vararg tags: String) = timer(name, *tags)?.count() ?: 0L
        val lag = count("staygate.outbox.dispatch.lag")
        val claimDelay = count("staygate.delivery.claim.delay", "destination", "naver")
        val send = count("staygate.delivery.send", "destination", "naver")
        val store = count("staygate.delivery.store", "destination", "naver", "op", "record")
        val batch = count("staygate.delivery.batch", "destination", "naver")
        val round = count("staygate.outbox.dispatch.round")
        val roundSize = meterRegistry.find("staygate.outbox.dispatch.events").summary()?.totalAmount() ?: 0.0

        holdOne()
        clock.advance(Duration.ofMillis(300)) // 이벤트 발생 0.3초 뒤 디스패치
        dispatcher.runOnce()
        clock.advance(Duration.ofMillis(500)) // 그 0.5초 뒤 워커가 가져감
        worker.runOnce("naver")

        assertThat(count("staygate.outbox.dispatch.lag") - lag).isEqualTo(2) // 예약 1 + 재고 1
        assertThat(timer("staygate.outbox.dispatch.lag")!!.max(TimeUnit.MILLISECONDS)).isGreaterThanOrEqualTo(300.0)
        // 디스패처 1회 실행 시간과 1회에 처리한 이벤트 수 (단계 안의 병목을 나누기 위함)
        assertThat(count("staygate.outbox.dispatch.round") - round).isEqualTo(1)
        assertThat(meterRegistry.find("staygate.outbox.dispatch.events").summary()!!.totalAmount() - roundSize).isEqualTo(2.0)
        // naver 작업은 재고 1건(API 예약은 채널 대상이 없다). 대기 = 변경 발생부터 가져갈 때까지
        assertThat(count("staygate.delivery.claim.delay", "destination", "naver") - claimDelay).isEqualTo(1)
        assertThat(timer("staygate.delivery.claim.delay", "destination", "naver")!!.max(TimeUnit.MILLISECONDS)).isGreaterThanOrEqualTo(800.0)
        assertThat(count("staygate.delivery.send", "destination", "naver") - send).isEqualTo(1)
        assertThat(count("staygate.delivery.store", "destination", "naver", "op", "record") - store).isEqualTo(1) // 배치 결과 기록 1번 (ADR 0010-2)
        assertThat(count("staygate.delivery.batch", "destination", "naver") - batch).isEqualTo(1)
    }

    @Test
    fun `실패와 DLQ도 결과 태그로 센다`() {
        fx.room("rt-1", checkIn, days = 1, total = 5)
        val failed = counter("staygate.delivery.attempts", "destination", "naver", "outcome", "failed")
        val dlq = counter("staygate.delivery.attempts", "destination", "naver", "outcome", "dlq")
        holdOne()
        dispatcher.runOnce()

        faults("naver", """{"failureRate":1.0}""")
        worker.runOnce("naver")
        faults("naver", """{"rejectRate":1.0}""")
        clock.advance(Duration.ofSeconds(31))
        worker.runOnce("naver")

        assertThat(counter("staygate.delivery.attempts", "destination", "naver", "outcome", "failed") - failed).isEqualTo(1.0)
        assertThat(counter("staygate.delivery.attempts", "destination", "naver", "outcome", "dlq") - dlq).isEqualTo(1.0)
    }

    @Test
    fun `처리 대기 이벤트와 대상별 대기 작업·DLQ 수를 게이지로 보여준다`() {
        fx.room("rt-1", checkIn, days = 2, total = 5)
        holds.hold(HoldCommand("c1", "k-g", fx.quote("rt-1", checkIn, checkIn.plusDays(2)).quoteId))

        gauges.refresh()
        assertThat(gauge("staygate.outbox.undispatched")).isEqualTo(3.0) // 예약 1 + 재고 2

        dispatcher.runOnce()
        mongoTemplate.updateFirst(
            Query(Criteria.where("destination").`is`("agoda")),
            Update().set("status", DeliveryStatus.DLQ),
            OutboxDelivery::class.java,
        )
        gauges.refresh()

        assertThat(gauge("staygate.outbox.undispatched")).isZero()
        assertThat(gauge("staygate.delivery.pending", "destination", "naver")).isEqualTo(2.0)
        assertThat(gauge("staygate.delivery.pending", "destination", "agoda")).isEqualTo(1.0)
        assertThat(gauge("staygate.delivery.dlq", "destination", "agoda")).isEqualTo(1.0)
        assertThat(gauge("staygate.delivery.dlq", "destination", "naver")).isZero()
    }

    @Test
    fun `대사 결과의 채널별 불일치 수를 게이지로 보여준다`() {
        fx.room("rt-1", checkIn, days = 1, total = 5) // 시드만 있고 아직 어느 채널에도 노출되지 않았다

        reconciler.runOnce(ReconciliationTrigger.MANUAL)

        assertThat(gauge("staygate.reconciliation.mismatches", "channel", "naver", "kind", "missing")).isEqualTo(1.0)
        assertThat(gauge("staygate.reconciliation.mismatches", "channel", "naver", "kind", "lagging")).isZero()
    }
}
