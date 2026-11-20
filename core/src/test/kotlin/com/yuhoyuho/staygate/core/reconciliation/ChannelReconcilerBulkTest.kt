package com.yuhoyuho.staygate.core.reconciliation

import com.yuhoyuho.staygate.contracts.channel.Channels
import com.yuhoyuho.staygate.contracts.channel.ResourceType
import com.yuhoyuho.staygate.core.outbox.DeliveryStatus
import com.yuhoyuho.staygate.core.outbox.DeliveryStore
import com.yuhoyuho.staygate.core.outbox.OutboxDispatcher
import com.yuhoyuho.staygate.core.reservation.HoldCommand
import com.yuhoyuho.staygate.core.reservation.HoldService
import com.yuhoyuho.staygate.core.support.DeliveryTest
import com.yuhoyuho.staygate.core.support.DeliveryTestBase
import com.yuhoyuho.staygate.core.support.Fixtures
import io.micrometer.core.instrument.MeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import java.time.Duration
import java.time.LocalDate

/** 대사의 다시 열기 묶음 처리 (ADR 0010-4). 조건과 결과 의미는 키마다 열던 때와 같다 (ChannelReconcilerTest). */
@DeliveryTest
class ChannelReconcilerBulkTest(
    @Autowired private val reconciler: ChannelReconciler,
    @Autowired private val dispatcher: OutboxDispatcher,
    @Autowired private val store: DeliveryStore,
    @Autowired private val holds: HoldService,
    @Autowired private val meterRegistry: MeterRegistry,
    @Autowired private val fx: Fixtures,
) : DeliveryTestBase() {

    private val checkIn = LocalDate.of(2026, 12, 24)

    private fun updates() = meterRegistry.find("mongodb.driver.commands")
        .tags("collection", "outbox_deliveries", "command", "update").timers().sumOf { it.count() }

    private fun result(run: ReconciliationRun, channel: String) = run.channels.single { it.channel == channel }

    @Test
    fun `다시 열 키가 여러 개여도 채널마다 Mongo 쓰기 한 번으로 다시 연다`() {
        fx.room("rt-1", checkIn, days = 3, total = 5) // 시드만 있어 모든 채널에서 3일 모두 missing
        val before = updates()

        val run = reconciler.runOnce(ReconciliationTrigger.MANUAL)

        assertThat(run.channels).allSatisfy { assertThat(it.reopened).isEqualTo(3) }
        assertThat(updates() - before).isEqualTo(Channels.ALL.size.toLong()) // 예전: 채널 8 × 키 3 = 24번
        assertThat(jobs("naver")).hasSize(3).allSatisfy { assertThat(it.status).isEqualTo(DeliveryStatus.PENDING) }
    }

    @Test
    fun `한 묶음 안에서 보내는 중인 작업만 빼고 나머지는 다시 연다`() {
        fx.room("rt-1", checkIn, days = 3, total = 5)
        holds.hold(HoldCommand("c1", "k1", fx.quote("rt-1", checkIn, checkIn.plusDays(1)).quoteId)) // 첫날만 변경
        dispatcher.runOnce()
        val claimed = store.claim("naver", clock.instant(), Duration.ofSeconds(30), 20).single() // 첫날 작업을 보내는 중

        val run = reconciler.runOnce(ReconciliationTrigger.MANUAL)

        assertThat(result(run, "naver").missing).isEqualTo(3)
        assertThat(result(run, "naver").reopened).isEqualTo(2) // 보내는 중인 첫날은 다음 주기에 다시 판단
        assertThat(job("naver", ResourceType.INVENTORY, claimed.resourceKey)).satisfies({
            assertThat(it.status).isEqualTo(DeliveryStatus.IN_FLIGHT)
            assertThat(it.leaseToken).isEqualTo(claimed.leaseToken)
        })
        assertThat(result(run, "agoda").reopened).isEqualTo(3)
    }
}
