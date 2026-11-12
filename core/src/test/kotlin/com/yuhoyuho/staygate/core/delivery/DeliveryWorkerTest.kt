package com.yuhoyuho.staygate.core.delivery

import com.yuhoyuho.staygate.contracts.CommandIds
import com.yuhoyuho.staygate.contracts.channel.Channels
import com.yuhoyuho.staygate.contracts.channel.ResourceType
import com.yuhoyuho.staygate.core.outbox.DeliveryStatus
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

/** 전달 워커: 상태 기반 전송·commandId·결과 분기·재시도·DLQ (구현 명세 4.2·4.3). */
@DeliveryTest
class DeliveryWorkerTest(
    @Autowired private val worker: DeliveryWorker,
    @Autowired private val dispatcher: OutboxDispatcher,
    @Autowired private val holds: HoldService,
    @Autowired private val fx: Fixtures,
) : DeliveryTestBase() {

    private val checkIn = LocalDate.of(2026, 12, 24)
    private val key = "rt-1:2026-12-24"
    private var seq = 0

    private fun hold(nights: Long = 1) {
        val quote = fx.quote("rt-1", checkIn, checkIn.plusDays(nights))
        holds.hold(HoldCommand("c1", "k-${seq++}", quote.quoteId))
    }

    private fun deliver(channel: String = "naver") {
        dispatcher.runOnce()
        worker.runOnce(channel)
    }

    private fun naverJob(resourceKey: String = key): OutboxDelivery = job("naver", ResourceType.INVENTORY, resourceKey)

    private fun afterBackoff() = clock.advance(Duration.ofSeconds(31)) // 백오프 상한 30초를 넘긴다

    private fun naverOnly() = Query(Criteria.where("destination").`is`("naver"))

    @Test
    fun `재고 변경을 최신 가용 재고와 재고 버전으로 보내고 작업을 완료한다`() {
        fx.room("rt-1", checkIn, days = 1, total = 5)
        hold()

        deliver()

        assertThat(exposed("naver", "rt-1", "2026-12-24")!!.get("available").asInt()).isEqualTo(4)
        assertThat(exposed("naver", "rt-1", "2026-12-24")!!.get("appliedVersion").asLong()).isEqualTo(1)
        assertThat(naverJob()).satisfies({
            assertThat(it.status).isEqualTo(DeliveryStatus.DONE)
            assertThat(it.sentVersion).isEqualTo(1)
            assertThat(it.attempts).isZero()
            assertThat(it.pendingSince).isNull()
            assertThat(it.leaseToken).isNull()
            assertThat(it.lastCommandId).isEqualTo(CommandIds.of("naver", ResourceType.INVENTORY, key, 1))
        })
    }

    @Test
    fun `보내기 직전에 최신 상태를 다시 읽어 중간 버전은 보내지 않는다`() {
        fx.room("rt-1", checkIn, days = 1, total = 5)
        repeat(3) { hold() } // 재고 버전 1, 2, 3

        deliver()

        assertThat(exposed("naver", "rt-1", "2026-12-24")!!.get("appliedVersion").asLong()).isEqualTo(3)
        assertThat(exposed("naver", "rt-1", "2026-12-24")!!.get("available").asInt()).isEqualTo(2)
        assertThat(stats("naver").get("applied").asLong()).isEqualTo(1)
    }

    @Test
    fun `채널마다 따로 보내 모든 채널이 같은 값을 노출한다`() {
        fx.room("rt-1", checkIn, days = 1, total = 5)
        hold()

        dispatcher.runOnce()
        Channels.ALL.forEach { worker.runOnce(it) }

        Channels.ALL.forEach { assertThat(exposed(it, "rt-1", "2026-12-24")!!.get("available").asInt()).`as`(it).isEqualTo(4) }
    }

    @Test
    fun `실패한 뒤 상태가 바뀌면 재시도는 새 commandId로 최신 버전을 보내 반영된다`() {
        fx.room("rt-1", checkIn, days = 1, total = 5)
        hold()
        faults("naver", """{"failureRate":1.0}""")
        deliver()
        val failed = naverJob()
        assertThat(failed.status).isEqualTo(DeliveryStatus.PENDING)
        assertThat(failed.attempts).isEqualTo(1)
        assertThat(failed.lastError).isNotBlank()
        assertThat(failed.lastCommandId).isEqualTo(CommandIds.of("naver", ResourceType.INVENTORY, key, 1))
        assertThat(failed.nextAttemptAt).isAfterOrEqualTo(clock.instant()).isBeforeOrEqualTo(clock.instant().plusSeconds(1))

        hold() // 재고 버전 2
        clearFaults()
        afterBackoff()
        deliver()

        val done = naverJob()
        assertThat(done.lastCommandId).isEqualTo(CommandIds.of("naver", ResourceType.INVENTORY, key, 2)).isNotEqualTo(failed.lastCommandId)
        assertThat(done.status).isEqualTo(DeliveryStatus.DONE)
        assertThat(exposed("naver", "rt-1", "2026-12-24")!!.get("appliedVersion").asLong()).isEqualTo(2)
    }

    @Test
    fun `응답이 유실돼도 같은 버전 재시도는 같은 commandId라 한 번만 적용된다`() {
        fx.room("rt-1", checkIn, days = 1, total = 5)
        hold()
        faults("naver", """{"responseLossRate":1.0,"lossDelayMs":2000}""")
        deliver()
        assertThat(naverJob().status).isEqualTo(DeliveryStatus.PENDING)
        assertThat(naverJob().lastError).containsIgnoringCase("timeout")

        clearFaults()
        afterBackoff()
        deliver()

        assertThat(naverJob().status).isEqualTo(DeliveryStatus.DONE)
        val s = stats("naver")
        assertThat(s.get("applied").asLong()).isEqualTo(1)
        assertThat(s.get("replayed").asLong()).isEqualTo(1)
        assertThat(s.get("duplicateApplies").asLong()).isZero()
    }

    @Test
    fun `대상이 이미 반영한 버전이면 보내지 않고 작업을 끝낸다`() {
        fx.room("rt-1", checkIn, days = 1, total = 5)
        hold()
        deliver()
        // 같은 버전으로 작업만 다시 열린 상황 (예: 수동 재처리)
        mongoTemplate.updateMulti(naverOnly(), Update().set("status", DeliveryStatus.PENDING), OutboxDelivery::class.java)

        worker.runOnce("naver")

        assertThat(naverJob().status).isEqualTo(DeliveryStatus.DONE)
        val s = stats("naver")
        assertThat(s.get("applied").asLong() + s.get("replayed").asLong() + s.get("stale").asLong()).isEqualTo(1) // 처음 한 번만 보냈다
    }

    @Test
    fun `재시도 한도에 이르면 DLQ로 보내고 같은 채널의 다른 작업은 계속 처리된다`() {
        fx.room("rt-1", checkIn, days = 2, total = 5)
        hold(nights = 2) // 24일·25일 두 작업
        dispatcher.runOnce()
        mongoTemplate.updateFirst(
            Query(Criteria.where("destination").`is`("naver").and("resourceKey").`is`(key)),
            Update().set("attempts", 9),
            OutboxDelivery::class.java,
        )
        faults("naver", """{"failureRate":1.0}""")

        worker.runOnce("naver")

        assertThat(naverJob().status).isEqualTo(DeliveryStatus.DLQ)
        assertThat(naverJob().attempts).isEqualTo(10)
        assertThat(naverJob("rt-1:2026-12-25").status).isEqualTo(DeliveryStatus.PENDING)

        clearFaults()
        afterBackoff()
        worker.runOnce("naver")

        assertThat(naverJob().status).isEqualTo(DeliveryStatus.DLQ) // 새 버전·대사가 다시 열기 전까지 그대로
        assertThat(naverJob("rt-1:2026-12-25").status).isEqualTo(DeliveryStatus.DONE)
    }

    @Test
    fun `계약 오류(400)는 재시도하지 않고 바로 DLQ로 보낸다`() {
        fx.room("rt-1", checkIn, days = 1, total = 5)
        hold()
        faults("naver", """{"rejectRate":1.0}""")

        deliver()

        assertThat(naverJob().status).isEqualTo(DeliveryStatus.DLQ)
        assertThat(naverJob().attempts).isEqualTo(1)
        assertThat(naverJob().lastError).contains("400")
    }

    @Test
    fun `다음 시도 시각이 안 된 작업은 가져가지 않는다`() {
        fx.room("rt-1", checkIn, days = 1, total = 5)
        hold()
        dispatcher.runOnce()
        mongoTemplate.updateMulti(naverOnly(), Update().set("nextAttemptAt", clock.instant().plusSeconds(10)), OutboxDelivery::class.java)

        worker.runOnce("naver")

        assertThat(naverJob().status).isEqualTo(DeliveryStatus.PENDING)
        assertThat(exposed("naver", "rt-1", "2026-12-24")).isNull()
    }
}
