package com.yuhoyuho.staygate.core.reservation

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
