package com.yuhoyuho.staygate.core.reservation

import com.yuhoyuho.staygate.core.common.time.nowMillis
import com.yuhoyuho.staygate.core.inventory.LedgerTransition
import com.yuhoyuho.staygate.core.support.Fixtures
import com.yuhoyuho.staygate.core.support.IntegrationTest
import com.yuhoyuho.staygate.core.support.IntegrationTestBase
import io.micrometer.core.instrument.MeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.bson.Document
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import java.time.Duration
import java.time.LocalDate
import java.util.concurrent.TimeUnit

/** 코드 리뷰 #1: 만료에 계속 실패하는 예약이 배치 앞자리를 막아 뒤의 HOLD가 영영 만료되지 않으면 안 된다. */
@IntegrationTest
class ExpiryWorkerTest(
    @Autowired private val holds: HoldService,
    @Autowired private val transitions: TransitionService,
    @Autowired private val meterRegistry: MeterRegistry,
    @Autowired private val fx: Fixtures,
) : IntegrationTestBase() {

    private val day = LocalDate.of(2026, 12, 24)

    private fun hold(roomType: String, key: String): String {
        fx.room(roomType, day, days = 1, total = 1)
        val quoteId = fx.quote(roomType, day, day.plusDays(1)).quoteId
        return holds.hold(HoldCommand("c1", key, quoteId)).body.reservationId
    }

    private fun breakCounter(roomType: String, held: Int) = mongoTemplate.getCollection("inventory_days")
        .updateOne(Document("roomTypeId", roomType), Document("\$set", Document("held", held)))

    @Test
    fun `만료에 계속 실패하는 예약이 있어도 뒤의 예약은 만료된다`() {
        val broken = hold("broken", "k1")
        clock.advance(Duration.ofMinutes(1))
        val healthy = hold("healthy", "k2")
        breakCounter("broken", held = 0) // 반환 가드가 매번 실패하게 만든다 (버그·수동 수정 상황)
        clock.advance(Duration.ofMinutes(15))
        val worker = ExpiryWorker(mongoTemplate, transitions, meterRegistry, clock, batchSize = 1, failureBackoff = Duration.ofMinutes(1))

        repeat(3) { worker.runOnce() }

        val statuses = fx.reservations().associate { it.reservationId to it.status }
        assertThat(statuses[healthy]).isEqualTo(ReservationStatus.EXPIRED)
        assertThat(statuses[broken]).isEqualTo(ReservationStatus.HOLD)
    }

    @Test
    fun `만료 처리 지연을 만료 예정 시각부터 잰다`() {
        hold("late", "k1") // HOLD 만료 10분
        clock.advance(Duration.ofMinutes(15)) // 만료 예정 시각보다 5분 늦게 처리
        val lag = meterRegistry.find("staygate.hold.expiry.lag").timer()?.count() ?: 0L
        val worker = ExpiryWorker(mongoTemplate, transitions, meterRegistry, clock, batchSize = 10, failureBackoff = Duration.ofMinutes(1))

        assertThat(worker.runOnce()).isEqualTo(1)

        val timer = meterRegistry.find("staygate.hold.expiry.lag").timer()!!
        assertThat(timer.count() - lag).isEqualTo(1)
        assertThat(timer.max(TimeUnit.MINUTES)).isGreaterThanOrEqualTo(5.0)
    }

    @Test
    fun `outbox 이벤트 시각은 작업을 시작한 시각이 아니라 기록한 시각이다`() {
        val id = hold("batch", "k1")
        clock.advance(Duration.ofMinutes(15))
        val batchStartedAt = clock.nowMillis() // 만료 워커는 배치 시작 시각 하나로 여러 건을 차례로 처리한다
        clock.advance(Duration.ofSeconds(20)) // 앞선 건들을 처리하는 데 20초가 걸렸다

        transitions.expire(id, batchStartedAt)

        // ADR 0010-1: 전파 지연은 "이벤트 생성"부터 잰다 (PLAN 7절). 앞선 처리 시간이 전파 지연에 섞이면 안 된다
        val expiryEvents = fx.outbox().filter { it.occurredAt > batchStartedAt.minusSeconds(1) }
        assertThat(expiryEvents.map { it.type }).contains(ReservationStatus.EXPIRED.name)
        assertThat(expiryEvents.map { it.occurredAt }).containsOnly(clock.nowMillis())
        assertThat(fx.reservations().single { it.reservationId == id }.status).isEqualTo(ReservationStatus.EXPIRED)
    }

    @Test
    fun `만료 대상을 병렬로 처리해도 모두 한 번씩 만료되고 재고는 정확히 돌아온다`() {
        // 같은 날짜·객실 타입 8건: 병렬 만료가 같은 재고 문서를 동시에 바꿔 쓰기 충돌·재시도가 난다 (ADR 0010, U0)
        fx.room("hot", day, days = 1, total = 8)
        val quoteIds = (1..8).map { fx.quote("hot", day, day.plusDays(1)).quoteId }
        quoteIds.forEachIndexed { i, q -> holds.hold(HoldCommand("c1", "k-$i", q)) }
        clock.advance(Duration.ofMinutes(15))
        val worker = ExpiryWorker(mongoTemplate, transitions, meterRegistry, clock, batchSize = 100, failureBackoff = Duration.ofMinutes(1), parallelism = 4)

        assertThat(worker.runOnce()).isEqualTo(8)

        assertThat(fx.reservations()).hasSize(8).allSatisfy { assertThat(it.status).isEqualTo(ReservationStatus.EXPIRED) }
        assertThat(fx.day("hot", day).held).isZero()
        assertThat(fx.ledger("hot").count { it.transition == LedgerTransition.EXPIRE }).isEqualTo(8)
        assertThat(fx.outbox().count { it.type == ReservationStatus.EXPIRED.name }).isEqualTo(8)
        worker.destroy()
    }

    @Test
    fun `실패한 예약은 대기 시간이 지나면 다시 시도한다`() {
        val id = hold("flaky", "k1")
        breakCounter("flaky", held = 0)
        clock.advance(Duration.ofMinutes(15))
        val worker = ExpiryWorker(mongoTemplate, transitions, meterRegistry, clock, batchSize = 10, failureBackoff = Duration.ofMinutes(1))
        worker.runOnce() // 실패 → 1분 동안 건너뜀

        breakCounter("flaky", held = 1) // 운영자가 카운터를 바로잡음
        assertThat(worker.runOnce()).isZero()
        clock.advance(Duration.ofMinutes(1))

        assertThat(worker.runOnce()).isEqualTo(1)
        assertThat(fx.reservations().single { it.reservationId == id }.status).isEqualTo(ReservationStatus.EXPIRED)
    }
}
