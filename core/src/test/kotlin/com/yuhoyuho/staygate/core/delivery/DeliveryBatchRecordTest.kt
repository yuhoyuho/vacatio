package com.yuhoyuho.staygate.core.delivery

import com.yuhoyuho.staygate.contracts.channel.ResourceType
import com.yuhoyuho.staygate.core.channel.ChannelPort
import com.yuhoyuho.staygate.core.channel.ChannelProperties
import com.yuhoyuho.staygate.core.outbox.Confirmed
import com.yuhoyuho.staygate.core.outbox.DeliveryStatus
import com.yuhoyuho.staygate.core.outbox.DeliveryStore
import com.yuhoyuho.staygate.core.outbox.Failed
import com.yuhoyuho.staygate.core.outbox.OutboxDelivery
import com.yuhoyuho.staygate.core.outbox.OutboxDispatcher
import com.yuhoyuho.staygate.core.reservation.HoldCommand
import com.yuhoyuho.staygate.core.reservation.HoldService
import com.yuhoyuho.staygate.core.support.DeliveryTest
import com.yuhoyuho.staygate.core.support.DeliveryTestBase
import com.yuhoyuho.staygate.core.support.Fixtures
import io.micrometer.core.instrument.MeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import com.yuhoyuho.staygate.core.doorlock.CredentialConfirmations
import com.yuhoyuho.staygate.core.doorlock.DoorlockPort
import com.yuhoyuho.staygate.core.doorlock.DoorlockProperties
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.data.mongodb.core.query.Criteria
import org.springframework.data.mongodb.core.query.Query
import org.springframework.data.mongodb.core.query.Update
import java.time.Duration
import java.time.LocalDate

/**
 * 배치 단위 완료·실패 기록 (ADR 0010-2·3). 워커는 배치의 결과를 bulk 한 번으로 기록하고,
 * lease를 잃은 작업은 기록에서 빠진다 (예전 작업마다의 findOneAndUpdate와 같은 조건 `_id + leaseToken`).
 */
@DeliveryTest
class DeliveryBatchRecordTest(
    @Autowired private val worker: DeliveryWorker,
    @Autowired private val store: DeliveryStore,
    @Autowired private val dispatcher: OutboxDispatcher,
    @Autowired private val holds: HoldService,
    @Autowired private val reader: DeliveryStateReader,
    @Autowired private val port: ChannelPort,
    @Autowired private val channels: ChannelProperties,
    @Autowired private val backoff: DeliveryBackoff,
    @Autowired private val meterRegistry: MeterRegistry,
    @Autowired private val destinations: DeliveryDestinations,
    @Autowired private val doorlockPort: DoorlockPort,
    @Autowired private val doorlock: DoorlockProperties,
    @Autowired private val confirmations: CredentialConfirmations,
    @Autowired private val fx: Fixtures,
) : DeliveryTestBase() {

    private val checkIn = LocalDate.of(2026, 12, 24)
    private val lease = Duration.ofSeconds(30)
    private val keys = (0L..2L).map { "rt-1:${checkIn.plusDays(it)}" }

    @BeforeEach
    fun 재고_3일_변경() {
        fx.room("rt-1", checkIn, days = 3, total = 5)
        holds.hold(HoldCommand("c1", "k1", fx.quote("rt-1", checkIn, checkIn.plusDays(3)).quoteId))
        dispatcher.runOnce()
    }

    private fun naverJob(key: String): OutboxDelivery = job("naver", ResourceType.INVENTORY, key)

    private fun claimAll(): Map<String, OutboxDelivery> =
        store.claim("naver", clock.instant(), lease, 20).associateBy { it.resourceKey }.also { assertThat(it).hasSize(3) }

    @Test
    fun `배치의 완료·실패를 한 번에 기록하고 lease를 잃은 작업만 빠진다`() {
        val claimed = claimAll()
        // 세 번째 작업은 lease가 끝나 다른 워커가 다시 잡았다
        mongoTemplate.updateFirst(
            Query(Criteria.where("resourceKey").`is`(keys[2]).and("destination").`is`("naver")),
            Update().set("leaseToken", "other-worker"),
            OutboxDelivery::class.java,
        )
        val now = clock.instant()

        val recorded = store.recordAll(
            listOf(
                Confirmed(claimed.getValue(keys[0]), confirmedVersion = 1, commandId = "c-0", readAt = now),
                Failed(claimed.getValue(keys[1]), commandId = "c-1", error = "HTTP 500", nextAttemptAt = now.plusSeconds(2), dlq = false),
                Confirmed(claimed.getValue(keys[2]), confirmedVersion = 1, commandId = "c-2", readAt = now),
            ),
            now,
        )

        assertThat(recorded).containsExactlyInAnyOrder(claimed.getValue(keys[0]).deliveryJobId, claimed.getValue(keys[1]).deliveryJobId)
        assertThat(naverJob(keys[0])).satisfies({
            assertThat(it.status).isEqualTo(DeliveryStatus.DONE)
            assertThat(it.sentVersion).isEqualTo(1)
            assertThat(it.leaseToken).isNull()
            assertThat(it.pendingSince).isNull()
            assertThat(it.lastCommandId).isEqualTo("c-0")
        })
        assertThat(naverJob(keys[1])).satisfies({
            assertThat(it.status).isEqualTo(DeliveryStatus.PENDING)
            assertThat(it.attempts).isEqualTo(1)
            assertThat(it.nextAttemptAt).isEqualTo(now.plusSeconds(2))
            assertThat(it.lastError).isEqualTo("HTTP 500")
            assertThat(it.leaseToken).isNull()
        })
        assertThat(naverJob(keys[2])).satisfies({
            assertThat(it.status).isEqualTo(DeliveryStatus.IN_FLIGHT)
            assertThat(it.leaseToken).isEqualTo("other-worker")
            assertThat(it.sentVersion).isZero()
        })
    }

    @Test
    fun `보내는 중 새 버전이 들어온 작업은 일괄 완료 뒤 바로 PENDING으로 다시 열린다`() {
        val claimed = claimAll().getValue(keys[0])
        val readAt = clock.instant().plusMillis(100)
        store.enqueue("naver", ResourceType.INVENTORY, keys[0], 2, readAt.plusMillis(50), readAt.plusMillis(60))

        store.recordAll(listOf(Confirmed(claimed, confirmedVersion = 1, commandId = "c1", readAt = readAt)), readAt.plusMillis(200))

        assertThat(naverJob(keys[0])).satisfies({
            assertThat(it.status).isEqualTo(DeliveryStatus.PENDING)
            assertThat(it.sentVersion).isEqualTo(1)
            assertThat(it.targetVersion).isEqualTo(2)
            assertThat(it.pendingSince).isEqualTo(readAt)
        })
    }

    @Test
    fun `DLQ 실패도 일괄 기록에 들어간다`() {
        val claimed = claimAll().getValue(keys[0])

        store.recordAll(listOf(Failed(claimed, "c1", "contract", clock.instant(), dlq = true)), clock.instant())

        assertThat(naverJob(keys[0]).status).isEqualTo(DeliveryStatus.DLQ)
        assertThat(naverJob(keys[0]).attempts).isEqualTo(1)
    }

    @Test
    fun `워커는 배치의 결과를 작업마다가 아니라 bulk 한 번으로 기록한다`() {
        fun commands(command: String) = meterRegistry.find("mongodb.driver.commands")
            .tags("collection", "outbox_deliveries", "command", command).timers().sumOf { it.count() }
        val findAndModify = commands("findAndModify")
        val updates = commands("update")

        assertThat(worker.runOnce("naver")).isEqualTo(3)

        assertThat(keys.map { naverJob(it).status }).containsOnly(DeliveryStatus.DONE)
        assertThat(commands("findAndModify") - findAndModify).isZero() // 예전: 작업마다 1번 (3번)
        assertThat(commands("update") - updates).isEqualTo(2) // claim 1번 + 결과 기록 bulk 1번
    }

    @Test
    fun `lease가 배치 최악 처리 시간의 2배보다 짧으면 기동에 실패한다`() {
        // 테스트 설정: 연결 1초 + 읽기 1초. 배치 32 / 스레드 8 → 최악 ⌈32/8⌉ × 2초 = 8초 → lease ≥ 16초
        fun worker(lease: Duration) = DeliveryWorker(
            store, reader, port, channels, backoff, meterRegistry, clock, destinations, doorlockPort, doorlock, confirmations,
            lease = lease, batchSize = 32, maxAttempts = 10, threadsPerChannel = 8,
        )

        assertThatThrownBy { worker(Duration.ofSeconds(15)) }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("lease")
        worker(Duration.ofSeconds(16)).destroy()
    }
}
