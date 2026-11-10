package com.yuhoyuho.staygate.core.reservation

import com.mongodb.client.MongoClient
import com.yuhoyuho.staygate.core.support.ApiClient
import com.yuhoyuho.staygate.core.support.ApiResponse
import com.yuhoyuho.staygate.core.support.Concurrency
import com.yuhoyuho.staygate.core.support.ConcurrencyTest
import com.yuhoyuho.staygate.core.support.Fixtures
import com.yuhoyuho.staygate.core.support.IndependentChecker
import com.yuhoyuho.staygate.core.support.IntegrationTestBase
import com.yuhoyuho.staygate.core.support.Stress
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.TestFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.server.LocalServerPort
import java.time.LocalDate
import kotlin.random.Random

/**
 * PLAN 6절 Phase 1 동시성 검증 (실제 HTTP → 트랜잭션 → Mongo). 판정은 응답 수가 아니라 DB 집계와 독립 검사기로 한다.
 * "초과 확정 0"은 중앙 승인 모델(A)에서의 보장이다.
 */
@ConcurrencyTest
class HoldConcurrencyTest(
    @LocalServerPort private val port: Int,
    @Autowired private val fx: Fixtures,
    @Autowired private val mongoClient: MongoClient,
) : IntegrationTestBase() {

    private val day = LocalDate.of(2026, 12, 24)
    private val api by lazy { ApiClient(port) }

    private fun distribution(label: String, responses: List<ApiResponse>) =
        println("$label 응답 분포: ${responses.groupingBy { "${it.status}${it.code?.let { c -> " $c" } ?: ""}" }.eachCount().toSortedMap()}")

    private fun assertIndependentCheckerClean() {
        val report = IndependentChecker.run(mongoClient, mongoTemplate)
        report.violations.forEach { println("VIOLATION [${it.check}] ${it.key}: ${it.detail}") }
        assertThat(report.violations).isEmpty()
    }

    private fun confirmedCount() = fx.reservations().count { it.status == ReservationStatus.CONFIRMED }

    /** 503(쓰기 충돌 재시도 소진)을 받으면 클라이언트가 지터를 두고 다시 보낸다 (PLAN: 재시도 조건에서 전량 판매). */
    private fun withClientRetry(maxAttempts: Int, random: Random, call: () -> ApiResponse): ApiResponse {
        var response = call()
        var attempt = 1
        while (response.status == 503 && attempt < maxAttempts) {
            Thread.sleep(random.nextLong(5, 50))
            response = call()
            attempt++
        }
        return response
    }

    @TestFactory
    fun `재고 10인 날짜에 1000건 동시 요청 - 안전성 확정은 10 이하이고 재고는 음수가 되지 않는다`() =
        Stress.repeated("안전성 1000건", reset = ::데이터와_시계_초기화) {
            fx.room("deluxe", day, days = 1, total = 10)
            val quoteId = fx.quote("deluxe", day, day.plusDays(1)).quoteId

            val responses = Concurrency.run(tasks = 1000, threads = 64) { i ->
                val hold = api.hold("c1", "safety-$i", quoteId)
                if (hold.status == 201) api.confirm(hold.text("reservationId")) else hold
            }

            distribution("안전성", responses)
            assertThat(responses.map { it.status }.toSet()).isSubsetOf(200, 409, 503)
            assertThat(confirmedCount()).isLessThanOrEqualTo(10)
            val inventory = fx.day("deluxe", day)
            assertThat(inventory.held).isGreaterThanOrEqualTo(0)
            assertThat(inventory.confirmed).isGreaterThanOrEqualTo(0).isLessThanOrEqualTo(10)
            assertThat(inventory.held + inventory.confirmed).isLessThanOrEqualTo(10)
            assertIndependentCheckerClean()
        }

    @TestFactory
    fun `재고 10인 날짜에 1000건 동시 요청 - 503을 재시도하면 HOLD 만료 없이 정확히 10건이 확정된다`() =
        Stress.repeated("전량 판매 1000건", reset = ::데이터와_시계_초기화) {
            fx.room("deluxe", day, days = 1, total = 10)
            val quoteId = fx.quote("deluxe", day, day.plusDays(1)).quoteId
            val random = Random(20261224)

            val responses = Concurrency.run(tasks = 1000, threads = 64) { i ->
                val hold = withClientRetry(maxAttempts = 30, random) { api.hold("c1", "sellout-$i", quoteId) }
                if (hold.status == 201) withClientRetry(maxAttempts = 30, random) { api.confirm(hold.text("reservationId")) } else hold
            }

            distribution("전량 판매", responses)
            assertThat(responses.count { it.status == 503 }).`as`("재시도 상한 안에 503이 남으면 실험 조건을 조정한다").isZero()
            assertThat(confirmedCount()).isEqualTo(10)
            assertThat(responses.count { it.status == 409 && it.code == "SOLD_OUT" }).isEqualTo(990)
            assertThat(fx.day("deluxe", day)).extracting("held", "confirmed").containsExactly(0, 10)
            assertIndependentCheckerClean()
        }

    @TestFactory
    fun `기간이 겹치는 1~3박 예약이 동시에 몰려도 모든 날짜에서 판매는 총재고 이하다`() =
        Stress.repeated("겹치는 기간 500건", reset = ::데이터와_시계_초기화) { round ->
            val seed = 1224L + round
            val random = Random(seed)
            println("겹치는 기간: seed=$seed")
            fx.room("deluxe", day, days = 5, total = 5) // 12/24 ~ 12/28
            // (체크인 오프셋, 박 수) 조합별 견적: 체크인 0~3일째, 1~3박, 마지막 날(12/28)을 넘지 않게
            val quotes = (0..3).flatMap { offset -> (1..3).filter { offset + it <= 5 }.map { offset to it } }
                .associateWith { (offset, nights) -> fx.quote("deluxe", day.plusDays(offset.toLong()), day.plusDays((offset + nights).toLong())).quoteId }
            val plan = (0 until 500).map { quotes.values.elementAt(random.nextInt(quotes.size)) }

            val responses = Concurrency.run(tasks = plan.size, threads = 64) { i ->
                val hold = api.hold("c1", "overlap-$round-$i", plan[i])
                if (hold.status == 201) api.confirm(hold.text("reservationId")) else hold
            }

            distribution("겹치는 기간", responses)
            (0 until 5).forEach { offset ->
                val date = day.plusDays(offset.toLong())
                val inventory = fx.day("deluxe", date)
                val sold = fx.reservations().count { it.status.holdsInventory && date.toString() in it.nights }
                assertThat(sold).`as`("$date 판매").isLessThanOrEqualTo(5)
                assertThat(inventory.held + inventory.confirmed).`as`("$date 카운터").isEqualTo(sold).isLessThanOrEqualTo(5)
            }
            assertIndependentCheckerClean()
        }
}
