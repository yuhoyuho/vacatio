package com.yuhoyuho.staygate.channelsim.receive

import com.yuhoyuho.staygate.contracts.channel.ApplyResult
import com.yuhoyuho.staygate.contracts.channel.InventoryCommand
import com.yuhoyuho.staygate.contracts.channel.ReservationStatusCommand
import org.assertj.core.api.Assertions.assertThat
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test

/** 수신 측 버전 규칙 (PLAN 5.4 "수신 측 방어", 구현 명세 5.1). */
class ChannelStateTest {

    private val state = ChannelState("naver")

    private fun inv(commandId: String, available: Int, version: Long) =
        state.applyInventory("rt-1", "2026-12-24", InventoryCommand(commandId, available, version))

    @Test
    fun `처음 받은 버전은 적용하고 그 버전을 반영 버전으로 돌려준다`() {
        val response = inv("c5", available = 7, version = 5)

        assertThat(response.result).isEqualTo(ApplyResult.APPLIED)
        assertThat(response.appliedVersion).isEqualTo(5)
        assertThat(response.replayed).isFalse()
        assertThat(state.inventory("rt-1", "2026-12-24")!!.available).isEqualTo(7)
    }

    @Test
    fun `반영한 버전보다 작거나 같은 버전은 STALE로 거절하고 값을 바꾸지 않는다`() {
        inv("c5", available = 7, version = 5)

        val older = inv("c3", available = 9, version = 3)
        val same = inv("c5b", available = 1, version = 5)

        assertThat(listOf(older, same)).allSatisfy {
            assertThat(it.result).isEqualTo(ApplyResult.STALE)
            assertThat(it.appliedVersion).isEqualTo(5)
        }
        assertThat(state.inventory("rt-1", "2026-12-24")!!.available).isEqualTo(7)
    }

    @Test
    fun `같은 commandId가 다시 오면 저장된 결과를 돌려주고 상태는 그대로다`() {
        inv("c5", available = 7, version = 5)
        inv("c6", available = 6, version = 6)

        val replay = inv("c5", available = 7, version = 5)

        assertThat(replay.result).isEqualTo(ApplyResult.APPLIED)
        assertThat(replay.appliedVersion).isEqualTo(5)
        assertThat(replay.replayed).isTrue()
        assertThat(state.inventory("rt-1", "2026-12-24")!!.appliedVersion).isEqualTo(6)
        assertThat(state.stats()).extracting("applied", "replayed", "stale").containsExactly(2L, 1L, 0L)
    }

    @Test
    fun `한 번도 바뀌지 않은 초기 재고(버전 0)도 처음이면 적용한다`() {
        // 시드한 재고는 version 0이다. 반영한 적 없음은 -1로 보므로 0도 새 버전이다 (대사가 초기 재고를 노출시킨다)
        assertThat(inv("c0", available = 10, version = 0).result).isEqualTo(ApplyResult.APPLIED)
        assertThat(inv("c0b", available = 10, version = 0).result).isEqualTo(ApplyResult.STALE)
    }

    @Test
    fun `재고 버전은 객실 타입·날짜마다 따로 비교한다`() {
        inv("c5", available = 7, version = 5)

        val otherDate = state.applyInventory("rt-1", "2026-12-25", InventoryCommand("d1", 3, 1))

        assertThat(otherDate.result).isEqualTo(ApplyResult.APPLIED)
    }

    @Test
    fun `예약 상태도 예약마다 버전으로 비교한다`() {
        state.applyReservation("r1", ReservationStatusCommand("a2", "naver-1", "CONFIRMED", 2))

        val stale = state.applyReservation("r1", ReservationStatusCommand("a1", "naver-1", "HOLD", 1))

        assertThat(stale.result).isEqualTo(ApplyResult.STALE)
        assertThat(state.reservation("r1")!!.status).isEqualTo("CONFIRMED")
    }

    @Test
    fun `같은 리소스에 서로 다른 버전이 동시에 100건 와도 최종 버전은 최대값이고 역행하지 않는다`() {
        val versions = (1L..100L).shuffled(kotlin.random.Random(42))

        concurrently(versions.size) { i -> inv("c-${versions[i]}", available = versions[i].toInt(), version = versions[i]) }

        val entry = state.inventory("rt-1", "2026-12-24")!!
        assertThat(entry.appliedVersion).isEqualTo(100)
        assertThat(entry.available).isEqualTo(100)
        assertThat(state.stats().duplicateApplies).isZero()
        assertThat(state.stats().applied + state.stats().stale).isEqualTo(100)
    }

    @Test
    fun `같은 commandId가 동시에 50건 와도 한 번만 적용된다`() {
        val results = concurrently(50) { inv("c5", available = 7, version = 5) }

        assertThat(results.count { !it.replayed }).isEqualTo(1)
        assertThat(results).allSatisfy { assertThat(it.result).isEqualTo(ApplyResult.APPLIED) }
        assertThat(state.stats()).extracting("applied", "replayed").containsExactly(1L, 49L)
    }

    private fun <T> concurrently(tasks: Int, task: (Int) -> T): List<T> {
        val pool = Executors.newFixedThreadPool(16)
        val start = CountDownLatch(1)
        try {
            val futures = (0 until tasks).map { i -> pool.submit(Callable { start.await(); task(i) }) }
            start.countDown()
            return futures.map { it.get(30, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
    }
}
