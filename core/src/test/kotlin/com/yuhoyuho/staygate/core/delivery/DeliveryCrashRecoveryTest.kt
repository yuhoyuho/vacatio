package com.yuhoyuho.staygate.core.delivery

import com.yuhoyuho.staygate.contracts.CommandIds
import com.yuhoyuho.staygate.contracts.channel.InventoryCommand
import com.yuhoyuho.staygate.contracts.channel.ResourceType
import com.yuhoyuho.staygate.core.channel.ChannelPort
import com.yuhoyuho.staygate.core.outbox.DeliveryStatus
import com.yuhoyuho.staygate.core.outbox.DeliveryStore
import com.yuhoyuho.staygate.core.outbox.OutboxDispatcher
import com.yuhoyuho.staygate.core.reservation.HoldCommand
import com.yuhoyuho.staygate.core.reservation.HoldService
import com.yuhoyuho.staygate.core.support.DeliveryTest
import com.yuhoyuho.staygate.core.support.DeliveryTestBase
import com.yuhoyuho.staygate.core.support.Fixtures
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import java.time.Duration
import java.time.LocalDate

/**
 * 워커 강제 종료 후 재시작 → 유실·중복 0 (PLAN 6절, 구현 명세 4.2 lease).
 * 크래시는 "작업을 잡고(claim) 완료 기록 전에 사라짐"으로 재현한다. 다른 워커는 lease가 끝난 뒤에만 이어받는다.
 */
@DeliveryTest
class DeliveryCrashRecoveryTest(
    @Autowired private val worker: DeliveryWorker,
    @Autowired private val store: DeliveryStore,
    @Autowired private val dispatcher: OutboxDispatcher,
    @Autowired private val holds: HoldService,
    @Autowired private val port: ChannelPort,
    @Autowired private val fx: Fixtures,
) : DeliveryTestBase() {

    private val lease = Duration.ofSeconds(30)

    @BeforeEach
    fun 재고_하나_변경() {
        val checkIn = LocalDate.of(2026, 12, 24)
        fx.room("rt-1", checkIn, days = 1, total = 5)
        holds.hold(HoldCommand("c1", "k1", fx.quote("rt-1", checkIn, checkIn.plusDays(1)).quoteId))
        dispatcher.runOnce()
    }

    private fun naverJob() = job("naver", ResourceType.INVENTORY, "rt-1:2026-12-24")

    @Test
    fun `작업을 잡은 워커가 보내기 전에 죽으면 lease가 끝난 뒤 다른 워커가 이어받아 한 번 반영한다`() {
        assertThat(store.claim("naver", clock.instant(), lease, 20)).hasSize(1) // 잡고 사라진 워커

        worker.runOnce("naver") // lease 중에는 아무도 가져가지 않는다
        assertThat(naverJob().status).isEqualTo(DeliveryStatus.IN_FLIGHT)
        assertThat(exposed("naver", "rt-1", "2026-12-24")).isNull()

        clock.advance(lease.plusSeconds(1))
        worker.runOnce("naver")

        assertThat(naverJob().status).isEqualTo(DeliveryStatus.DONE)
        assertThat(stats("naver").get("applied").asLong()).isEqualTo(1)
        assertThat(stats("naver").get("duplicateApplies").asLong()).isZero()
    }

    @Test
    fun `보내기는 했지만 완료 기록 전에 죽어도 재전송은 같은 commandId라 중복 적용되지 않는다`() {
        store.claim("naver", clock.instant(), lease, 20)
        val commandId = CommandIds.of("naver", ResourceType.INVENTORY, "rt-1:2026-12-24", 1)
        port.sendInventory("naver", "rt-1", "2026-12-24", InventoryCommand(commandId, 4, 1)) // 죽기 직전에 보낸 명령

        clock.advance(lease.plusSeconds(1))
        worker.runOnce("naver")

        assertThat(naverJob().status).isEqualTo(DeliveryStatus.DONE)
        val s = stats("naver")
        assertThat(s.get("applied").asLong()).isEqualTo(1)
        assertThat(s.get("replayed").asLong()).isEqualTo(1)
        assertThat(s.get("duplicateApplies").asLong()).isZero()
    }

    @Test
    fun `이미 잡힌 작업은 lease가 끝나기 전까지 다른 잡기에 포함되지 않는다`() {
        assertThat(store.claim("naver", clock.instant(), lease, 20)).hasSize(1)

        assertThat(store.claim("naver", clock.instant(), lease, 20)).isEmpty()
    }

    @Test
    fun `보내는 동안 새 변경이 오면 다시 PENDING이 되고 지연 기준은 상태를 읽은 시각으로 옮긴다`() {
        val claimed = store.claim("naver", clock.instant(), lease, 20).single()
        val readAt = clock.instant().plusMillis(100)
        // 보내는 사이 재고가 다시 바뀌어 디스패처가 목표 버전을 올렸다
        store.enqueue("naver", ResourceType.INVENTORY, "rt-1:2026-12-24", 2, readAt.plusMillis(50), readAt.plusMillis(60))

        store.complete(claimed, confirmedVersion = 1, commandId = "c1", now = readAt.plusMillis(200), readAt = readAt)

        assertThat(naverJob()).satisfies({
            assertThat(it.status).isEqualTo(DeliveryStatus.PENDING)
            assertThat(it.sentVersion).isEqualTo(1)
            assertThat(it.targetVersion).isEqualTo(2)
            // 예전 pendingSince(첫 변경 시각)를 그대로 두면 계속 바뀌는 리소스의 지연이 끝없이 커 보인다
            assertThat(it.pendingSince).isEqualTo(readAt)
        })
    }

    @Test
    fun `lease를 잃은 워커의 완료 처리는 버려진다`() {
        val stale = store.claim("naver", clock.instant(), lease, 20).single()
        clock.advance(lease.plusSeconds(1))
        val current = store.claim("naver", clock.instant(), lease, 20).single()

        val result = store.complete(stale, confirmedVersion = 1, commandId = "x", now = clock.instant())

        assertThat(result).isNull()
        assertThat(naverJob().status).isEqualTo(DeliveryStatus.IN_FLIGHT)
        assertThat(naverJob().leaseToken).isEqualTo(current.leaseToken).isNotEqualTo(stale.leaseToken)
        assertThat(naverJob().sentVersion).isZero()
    }
}
