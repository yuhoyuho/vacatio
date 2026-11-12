package com.yuhoyuho.staygate.core.delivery

import com.yuhoyuho.staygate.contracts.CommandIds
import com.yuhoyuho.staygate.contracts.channel.ApplyResult
import com.yuhoyuho.staygate.contracts.channel.InventoryCommand
import com.yuhoyuho.staygate.contracts.channel.ResourceType
import com.yuhoyuho.staygate.core.channel.ChannelPort
import com.yuhoyuho.staygate.core.channel.SendResult
import com.yuhoyuho.staygate.core.outbox.OutboxDispatcher
import com.yuhoyuho.staygate.core.reservation.HoldCommand
import com.yuhoyuho.staygate.core.reservation.HoldService
import com.yuhoyuho.staygate.core.reservation.TransitionService
import com.yuhoyuho.staygate.core.support.DeliveryTest
import com.yuhoyuho.staygate.core.support.DeliveryTestBase
import com.yuhoyuho.staygate.core.support.Fixtures
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import java.time.Duration
import java.time.LocalDate

/**
 * 버전 규칙 (PLAN 5.4·6절 필수 검증):
 * - 오래된 재고 재시도가 최신 값을 되돌리지 못한다
 * - 예약 A·B가 같은 날짜 재고를 번갈아 바꿔도 B의 정상 갱신이 STALE로 버려지지 않는다 (재고는 재고 버전으로 비교)
 */
@DeliveryTest
class DeliveryVersionTest(
    @Autowired private val worker: DeliveryWorker,
    @Autowired private val dispatcher: OutboxDispatcher,
    @Autowired private val holds: HoldService,
    @Autowired private val transitions: TransitionService,
    @Autowired private val port: ChannelPort,
    @Autowired private val fx: Fixtures,
) : DeliveryTestBase() {

    private val checkIn = LocalDate.of(2026, 12, 24)
    private var seq = 0

    private fun hold(): String {
        val quote = fx.quote("rt-1", checkIn, checkIn.plusDays(1))
        return holds.hold(HoldCommand("c1", "k-${seq++}", quote.quoteId)).body.reservationId
    }

    private fun deliver() {
        dispatcher.runOnce()
        worker.runOnce("naver")
    }

    private fun exposedNaver() = exposed("naver", "rt-1", "2026-12-24")!!

    @Test
    fun `대사·재시도로 최신 값이 반영된 뒤 늦게 온 오래된 명령은 STALE로 거절된다`() {
        fx.room("rt-1", checkIn, days = 1, total = 10)
        repeat(5) { hold() } // 재고 버전 5, 가용 5
        deliver()

        // 지연됐던 v3 명령이 이제야 도착한 상황
        val late = port.sendInventory("naver", "rt-1", "2026-12-24", InventoryCommand(CommandIds.of("naver", ResourceType.INVENTORY, "rt-1:2026-12-24", 3), 7, 3))

        assertThat(late).isInstanceOfSatisfying(SendResult.Acknowledged::class.java) {
            assertThat(it.response.result).isEqualTo(ApplyResult.STALE)
            assertThat(it.response.appliedVersion).isEqualTo(5)
        }
        assertThat(exposedNaver().get("available").asInt()).isEqualTo(5)
        assertThat(exposedNaver().get("appliedVersion").asLong()).isEqualTo(5)
    }

    @Test
    fun `지연 적용된 오래된 전송이 그 사이 반영된 최신 재고를 되돌리지 못한다`() {
        fx.room("rt-1", checkIn, days = 1, total = 10)
        hold() // v1
        faults("naver", """{"delayedApplyRate":1.0,"applyDelayMs":600}""")
        deliver() // v1 전송은 500을 받고, 시뮬레이터는 600ms 뒤에 v1을 적용하려 한다

        hold() // v2
        clearFaults()
        clock.advance(Duration.ofSeconds(31))
        deliver() // v2 반영
        awaitStale()

        assertThat(exposedNaver().get("appliedVersion").asLong()).isEqualTo(2)
        assertThat(exposedNaver().get("available").asInt()).isEqualTo(8)
    }

    @Test
    fun `예약 A·B가 같은 날짜 재고를 번갈아 바꿔도 모든 갱신이 반영되고 STALE이 없다`() {
        fx.room("rt-1", checkIn, days = 1, total = 10)
        val a = hold(); deliver() // 재고 v1 (A HOLD)
        val b = hold(); deliver() // 재고 v2 (B HOLD)
        transitions.confirm(a); deliver() // 재고 v3 (A 확정) — 예약 A의 버전은 2지만 재고는 재고 버전으로 비교한다
        transitions.cancel(b); deliver() // 재고 v4 (B 취소)

        val day = fx.day("rt-1", checkIn)
        assertThat(exposedNaver().get("appliedVersion").asLong()).isEqualTo(day.version).isEqualTo(4)
        assertThat(exposedNaver().get("available").asInt()).isEqualTo(day.total - day.held - day.confirmed).isEqualTo(9)
        assertThat(stats("naver").get("applied").asLong()).isEqualTo(4)
        assertThat(stats("naver").get("stale").asLong()).isZero()
    }

    /** 시뮬레이터가 지연 작업을 실제로 처리할 때까지 기다린다 (최대 5초). */
    private fun awaitStale() {
        val deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos()
        while (stats("naver").get("stale").asLong() < 1) {
            check(System.nanoTime() < deadline) { "지연된 v1이 5초 안에 도착하지 않았습니다" }
            Thread.sleep(20)
        }
    }
}
