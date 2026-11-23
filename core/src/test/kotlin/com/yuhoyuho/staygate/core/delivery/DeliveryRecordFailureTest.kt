package com.yuhoyuho.staygate.core.delivery

import com.mongodb.MongoSocketReadException
import com.mongodb.ServerAddress
import com.yuhoyuho.staygate.contracts.channel.ResourceType
import com.yuhoyuho.staygate.core.channel.ChannelPort
import com.yuhoyuho.staygate.core.channel.ChannelProperties
import com.yuhoyuho.staygate.core.outbox.DeliveryOutcome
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
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import com.yuhoyuho.staygate.core.doorlock.CredentialConfirmations
import com.yuhoyuho.staygate.core.doorlock.DoorlockPort
import com.yuhoyuho.staygate.core.doorlock.DoorlockProperties
import org.springframework.beans.factory.annotation.Autowired
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.util.concurrent.atomic.AtomicInteger

/**
 * 결과 기록(recordAll)이 Mongo 일시 오류로 실패할 때 (Phase 3 코드 리뷰 이월, 구현 명세 Q2).
 * 예전에는 예외가 그대로 올라가 이미 보낸 배치 전체가 lease(30초)가 끝날 때까지 IN_FLIGHT로 묶였다.
 * - 일시 오류는 기록을 다시 시도한다 (기록은 `_id + leaseToken` 조건이라 다시 해도 결과가 같다)
 * - 그래도 실패하면 잡은 작업을 바로 PENDING으로 돌려놓는다. 다음 회차가 같은 버전·같은 commandId로 다시 보내고, 채널은 저장된 결과를 돌려준다
 */
@DeliveryTest
class DeliveryRecordFailureTest(
    @Autowired private val store: DeliveryStore,
    @Autowired private val worker: DeliveryWorker,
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
    private val keys = (0L..2L).map { "rt-1:${checkIn.plusDays(it)}" }

    /** 처음 [failures]번의 recordAll을 Mongo 일시 오류로 실패시키는 저장소. */
    private inner class FlakyStore(private val failures: Int) : DeliveryStore(mongoTemplate) {
        val calls = AtomicInteger()

        override fun recordAll(outcomes: List<DeliveryOutcome>, now: Instant): Set<String> {
            if (calls.incrementAndGet() <= failures) throw MongoSocketReadException("테스트: 일시 오류", ServerAddress())
            return super.recordAll(outcomes, now)
        }
    }

    private fun workerWith(store: DeliveryStore) = DeliveryWorker(
        store, reader, port, channels, backoff, meterRegistry, clock, destinations, doorlockPort, doorlock, confirmations,
        lease = Duration.ofSeconds(30), batchSize = 32, maxAttempts = 10, threadsPerChannel = 8,
    )

    @BeforeEach
    fun 재고_3일_변경() {
        fx.room("rt-1", checkIn, days = 3, total = 5)
        holds.hold(HoldCommand("c1", "k1", fx.quote("rt-1", checkIn, checkIn.plusDays(3)).quoteId))
        dispatcher.runOnce()
    }

    @Test
    fun `결과 기록이 한 번 일시 실패해도 다시 시도해 배치를 기록한다`() {
        val flaky = FlakyStore(failures = 1)
        val w = workerWith(flaky)
        try {
            assertThat(w.runOnce("naver")).isEqualTo(3)
        } finally {
            w.destroy()
        }

        val naver = keys.map { job("naver", ResourceType.INVENTORY, it) }
        assertThat(naver).allSatisfy({
            assertThat(it.status).isEqualTo(DeliveryStatus.DONE)
            assertThat(it.leaseToken).isNull()
        })
        assertThat(flaky.calls.get()).isEqualTo(2)
        assertThat(stats("naver").get("applied").asInt()).isEqualTo(3)
    }

    @Test
    fun `결과 기록이 계속 실패하면 lease를 기다리지 않고 작업을 돌려놓고 다음 회차에 중복 적용 없이 끝난다`() {
        val w = workerWith(FlakyStore(failures = Int.MAX_VALUE))
        try {
            w.runOnce("naver")
        } finally {
            w.destroy()
        }

        val released = keys.map { job("naver", ResourceType.INVENTORY, it) }
        assertThat(released).allSatisfy({
            assertThat(it.status).isEqualTo(DeliveryStatus.PENDING)
            assertThat(it.leaseToken).isNull()
            assertThat(it.leaseUntil).isNull()
            assertThat(it.attempts).isZero()
            assertThat(it.nextAttemptAt).isBeforeOrEqualTo(clock.instant())
        })

        // lease 30초가 지나기 전(시계 그대로)에 정상 워커가 다시 잡아 같은 commandId로 보낸다
        assertThat(worker.runOnce("naver")).isEqualTo(3)

        assertThat(keys.map { job("naver", ResourceType.INVENTORY, it).status }).containsOnly(DeliveryStatus.DONE)
        val naver = stats("naver")
        assertThat(naver.get("applied").asInt()).isEqualTo(3)
        assertThat(naver.get("replayed").asInt()).isEqualTo(3)
        assertThat(naver.get("duplicateApplies").asInt()).isZero()
    }
}
