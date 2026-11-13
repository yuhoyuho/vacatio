package com.yuhoyuho.staygate.core.reconciliation

import com.yuhoyuho.staygate.contracts.channel.Channels
import com.yuhoyuho.staygate.contracts.channel.ResourceType
import com.yuhoyuho.staygate.core.common.time.nowMillis
import com.yuhoyuho.staygate.core.delivery.DeliveryWorker
import com.yuhoyuho.staygate.core.outbox.DeliveryStatus
import com.yuhoyuho.staygate.core.outbox.DeliveryStore
import com.yuhoyuho.staygate.core.outbox.OutboxDelivery
import com.yuhoyuho.staygate.core.outbox.OutboxDispatcher
import com.yuhoyuho.staygate.core.reservation.HoldCommand
import com.yuhoyuho.staygate.core.reservation.HoldService
import com.yuhoyuho.staygate.core.support.DeliveryTest
import com.yuhoyuho.staygate.core.support.DeliveryTestBase
import com.yuhoyuho.staygate.core.support.Fixtures
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.data.mongodb.core.query.Criteria
import org.springframework.data.mongodb.core.query.Query
import org.springframework.data.mongodb.core.query.Update
import java.time.Duration
import java.time.LocalDate

/**
 * 채널 재고 대사 (PLAN 6절 "장애 종료 후 2분 내 불일치 0"의 안전망, 구현 명세 7절).
 * 대사는 직접 보내지 않고 전달 작업을 다시 열기만 한다. 전송은 워커가 같은 규칙(상태 기반·commandId)으로 한다.
 */
@DeliveryTest
class ChannelReconcilerTest(
    @Autowired private val reconciler: ChannelReconciler,
    @Autowired private val worker: DeliveryWorker,
    @Autowired private val dispatcher: OutboxDispatcher,
    @Autowired private val store: DeliveryStore,
    @Autowired private val holds: HoldService,
    @Autowired private val fx: Fixtures,
) : DeliveryTestBase() {

    private val checkIn = LocalDate.of(2026, 12, 24)
    private val key = "rt-1:2026-12-24"

    private fun holdOne() {
        holds.hold(HoldCommand("c1", "k1", fx.quote("rt-1", checkIn, checkIn.plusDays(1)).quoteId))
        dispatcher.runOnce()
    }

    private fun deliverAll() = Channels.ALL.forEach { worker.runOnce(it) }

    private fun result(run: ReconciliationRun, channel: String) = run.channels.single { it.channel == channel }

    private fun allConverged(): Boolean {
        val day = fx.day("rt-1", checkIn)
        return Channels.ALL.all { ch -> exposed(ch, "rt-1", "2026-12-24")?.get("available")?.asInt() == day.total - day.held - day.confirmed }
    }

    @Test
    fun `채널이 상태를 잃으면 다음 대사에서 작업을 다시 열고 워커가 최신 값으로 수렴시킨다`() {
        fx.room("rt-1", checkIn, days = 1, total = 5)
        holdOne()
        deliverAll()
        simulator.reset() // 시뮬레이터 재시작 = 채널 노출 재고 유실 (ADR 0008-4)

        val run = reconciler.runOnce(ReconciliationTrigger.MANUAL)

        assertThat(run.channels).hasSize(Channels.ALL.size).allSatisfy {
            assertThat(it.checked).isEqualTo(1)
            assertThat(it.missing).isEqualTo(1)
            assertThat(it.reopened).isEqualTo(1)
            assertThat(it.error).isNull()
        }
        deliverAll()
        assertThat(allConverged()).isTrue()
    }

    @Test
    fun `한 번도 바뀌지 않은 초기 재고(버전 0)도 대사가 채널에 노출시킨다`() {
        fx.room("rt-1", checkIn, days = 1, total = 5) // outbox 이벤트가 없는 시드 재고

        reconciler.runOnce(ReconciliationTrigger.MANUAL)
        deliverAll()

        Channels.ALL.forEach {
            assertThat(exposed(it, "rt-1", "2026-12-24")!!.get("available").asInt()).`as`(it).isEqualTo(5)
            assertThat(exposed(it, "rt-1", "2026-12-24")!!.get("appliedVersion").asLong()).isZero()
        }
    }

    @Test
    fun `채널이 뒤처져 있으면 DLQ 작업도 다시 열어 수렴시킨다`() {
        fx.room("rt-1", checkIn, days = 1, total = 5)
        holdOne()
        mongoTemplate.updateFirst(
            Query(Criteria.where("destination").`is`("naver").and("resourceKey").`is`(key)),
            Update().set("status", DeliveryStatus.DLQ).set("attempts", 10),
            OutboxDelivery::class.java,
        )
        deliverAll() // naver만 DLQ라 못 받는다

        val run = reconciler.runOnce(ReconciliationTrigger.MANUAL)

        assertThat(result(run, "naver").missing + result(run, "naver").lagging).isEqualTo(1)
        assertThat(job("naver", ResourceType.INVENTORY, key)).satisfies({
            assertThat(it.status).isEqualTo(DeliveryStatus.PENDING)
            assertThat(it.attempts).isZero()
        })
        worker.runOnce("naver")
        assertThat(allConverged()).isTrue()
    }

    @Test
    fun `수렴한 상태에서 다시 돌리면 불일치도 다시 연 작업도 없다`() {
        fx.room("rt-1", checkIn, days = 1, total = 5)
        holdOne()
        deliverAll()

        repeat(2) {
            val run = reconciler.runOnce(ReconciliationTrigger.MANUAL)
            assertThat(run.channels).allSatisfy {
                assertThat(it.missing + it.lagging + it.corrupt).isZero()
                assertThat(it.reopened).isZero()
            }
        }
    }

    @Test
    fun `보내는 중인 작업은 건드리지 않는다`() {
        fx.room("rt-1", checkIn, days = 1, total = 5)
        holdOne()
        val claimed = store.claim("naver", clock.instant(), Duration.ofSeconds(30), 20).single()

        val run = reconciler.runOnce(ReconciliationTrigger.MANUAL)

        assertThat(result(run, "naver").missing).isEqualTo(1)
        assertThat(result(run, "naver").reopened).isZero()
        assertThat(job("naver", ResourceType.INVENTORY, key)).satisfies({
            assertThat(it.status).isEqualTo(DeliveryStatus.IN_FLIGHT)
            assertThat(it.leaseToken).isEqualTo(claimed.leaseToken)
        })
    }

    @Test
    fun `버전은 같은데 값이 다르면 자동 보정하지 않고 corrupt로 센다`() {
        fx.room("rt-1", checkIn, days = 1, total = 5)
        holdOne()
        deliverAll()
        simulator.reset()
        simulator.send("PUT", "/channels/naver/inventory/rt-1/2026-12-24", """{"commandId":"x","available":99,"version":1}""")

        val run = reconciler.runOnce(ReconciliationTrigger.MANUAL)

        assertThat(result(run, "naver").corrupt).isEqualTo(1)
        assertThat(result(run, "naver").reopened).isZero()
    }

    @Test
    fun `채널이 core 스냅샷보다 앞선 버전이면 corrupt로 세지 않고 다시 열지도 않는다`() {
        fx.room("rt-1", checkIn, days = 1, total = 5)
        holdOne()
        deliverAll()
        // 대사가 inventory_days를 읽은 뒤 새 변경(v2)이 채널에 먼저 반영된 상황 (트래픽 중 경합)
        simulator.send("PUT", "/channels/naver/inventory/rt-1/2026-12-24", """{"commandId":"ahead","available":3,"version":2}""")

        val run = reconciler.runOnce(ReconciliationTrigger.MANUAL)

        assertThat(result(run, "naver")).satisfies({
            assertThat(it.corrupt).isZero()
            assertThat(it.lagging).isZero()
            assertThat(it.reopened).isZero()
        })
    }

    @Test
    fun `재시도 대기 중인 작업을 다시 열어도 시도 횟수와 다음 시도 시각은 그대로다`() {
        fx.room("rt-1", checkIn, days = 1, total = 5)
        holdOne()
        val claimed = store.claim("naver", clock.instant(), Duration.ofSeconds(30), 20).single()
        val next = clock.nowMillis().plusSeconds(20)
        store.fail(claimed, "cmd-1", "HTTP 500", clock.instant(), next, dlq = false)
        clock.advance(Duration.ofSeconds(1))

        val run = reconciler.runOnce(ReconciliationTrigger.MANUAL)

        assertThat(result(run, "naver").missing).isEqualTo(1)
        assertThat(job("naver", ResourceType.INVENTORY, key)).satisfies({
            assertThat(it.status).isEqualTo(DeliveryStatus.PENDING)
            assertThat(it.attempts).isEqualTo(1) // 백오프·DLQ 상한이 대사 때문에 초기화되지 않는다
            assertThat(it.nextAttemptAt).isEqualTo(next)
        })
    }

    @Test
    fun `대사가 채널을 읽은 뒤에 갱신된 작업은 다시 열지 않는다`() {
        fx.room("rt-1", checkIn, days = 1, total = 5)
        val snapshotAt = clock.instant()
        clock.advance(Duration.ofSeconds(1))
        holdOne()
        deliverAll() // 스냅샷 뒤에 워커가 v1을 반영하고 DONE

        val reopened = store.reopen("naver", ResourceType.INVENTORY, key, coreVersion = 1, sentVersion = 0, now = clock.instant(), snapshotAt = snapshotAt)

        assertThat(reopened).isFalse()
        assertThat(job("naver", ResourceType.INVENTORY, key)).satisfies({
            assertThat(it.status).isEqualTo(DeliveryStatus.DONE)
            assertThat(it.sentVersion).isEqualTo(1)
        })
    }

    @Test
    fun `한 채널 조회가 실패해도 나머지 채널은 대사한다`() {
        fx.room("rt-1", checkIn, days = 1, total = 5)
        holdOne()
        faults("naver", """{"failureRate":1.0}""")

        val run = reconciler.runOnce(ReconciliationTrigger.MANUAL)

        assertThat(result(run, "naver").error).isNotBlank()
        assertThat(run.channels.filter { it.channel != "naver" }).allSatisfy {
            assertThat(it.error).isNull()
            assertThat(it.checked).isEqualTo(1)
        }
    }

    @Test
    fun `대사 결과는 실행 기록으로 남고 최근 것부터 조회된다`() {
        fx.room("rt-1", checkIn, days = 1, total = 5)
        val first = reconciler.runOnce(ReconciliationTrigger.MANUAL)
        clock.advance(Duration.ofSeconds(30))
        val second = reconciler.runOnce(ReconciliationTrigger.SCHEDULED)

        assertThat(reconciler.recent(10).map { it.runId }).containsExactly(second.runId, first.runId)
        assertThat(reconciler.recent(10).first().trigger).isEqualTo(ReconciliationTrigger.SCHEDULED)
        assertThat(second.finishedAt).isAfterOrEqualTo(second.startedAt)
    }
}
