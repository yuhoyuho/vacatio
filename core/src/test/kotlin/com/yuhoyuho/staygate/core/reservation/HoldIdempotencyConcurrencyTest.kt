package com.yuhoyuho.staygate.core.reservation

import com.yuhoyuho.staygate.core.support.ApiClient
import com.yuhoyuho.staygate.core.support.Concurrency
import com.yuhoyuho.staygate.core.support.ConcurrencyTest
import com.yuhoyuho.staygate.core.support.Fixtures
import com.yuhoyuho.staygate.core.support.IntegrationTestBase
import com.yuhoyuho.staygate.core.support.Stress
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.TestFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.server.LocalServerPort
import java.time.LocalDate

/** PLAN 5.3 필수 테스트: 같은 키 동시 요청 50건 → 예약 1건, 나머지는 같은 결과 (ADR 0007-4: 503 없이). */
@ConcurrencyTest
class HoldIdempotencyConcurrencyTest(
    @LocalServerPort private val port: Int,
    @Autowired private val fx: Fixtures,
) : IntegrationTestBase() {

    @TestFactory
    fun `같은 키로 동시에 50건을 보내면 예약은 1건이고 50건 모두 같은 예약을 받는다`() =
        Stress.repeated("같은 키 50건", reset = ::데이터와_시계_초기화) {
            val checkIn = LocalDate.of(2026, 12, 24)
            fx.room("deluxe", checkIn, days = 3, total = 10)
            val quoteId = fx.quote("deluxe", checkIn, checkIn.plusDays(3)).quoteId
            val api = ApiClient(port)

            val responses = Concurrency.run(tasks = 50, threads = 50) { api.hold("c1", "same-key", quoteId) }

            println("같은 키 50건 응답 분포: ${responses.groupingBy { it.status }.eachCount()}")
            assertThat(responses).allSatisfy { assertThat(it.status).isEqualTo(201) }
            assertThat(responses.map { it.text("reservationId") }.toSet()).hasSize(1)
            assertThat(fx.reservations()).hasSize(1)
            assertThat(fx.day("deluxe", checkIn).held).isEqualTo(1)
            assertThat(fx.ledger("deluxe")).hasSize(3)
        }
}
