package com.yuhoyuho.staygate.core.inbound

import com.mongodb.client.MongoClient
import com.yuhoyuho.staygate.core.inventory.InventoryLedgerEntry
import com.yuhoyuho.staygate.core.inventory.LedgerTransition
import com.yuhoyuho.staygate.core.reservation.ReservationStatus
import com.yuhoyuho.staygate.core.review.ReviewItem
import com.yuhoyuho.staygate.core.review.ReviewType
import com.yuhoyuho.staygate.core.support.ApiClient
import com.yuhoyuho.staygate.core.support.ApiResponse
import com.yuhoyuho.staygate.core.support.Concurrency
import com.yuhoyuho.staygate.core.support.ConcurrencyTest
import com.yuhoyuho.staygate.core.support.Fixtures
import com.yuhoyuho.staygate.core.support.IndependentChecker
import com.yuhoyuho.staygate.core.support.IntegrationTestBase
import com.yuhoyuho.staygate.core.support.ModelBChannels
import com.yuhoyuho.staygate.core.support.ModelBEvents.event
import com.yuhoyuho.staygate.core.support.Stress
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.TestFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.server.LocalServerPort
import tools.jackson.databind.json.JsonMapper
import java.time.LocalDate
import kotlin.random.Random

/**
 * 모델 B 동시 수신 (실제 HTTP, PLAN 6절 "재고 확보 실패 외부 확정 → 모두 PENDING_REVIEW").
 * 외부에서 이미 팔린 예약이 몰려도 중앙 재고는 넘치지 않고, 확보하지 못한 건은 하나도 빠짐없이 PENDING_REVIEW가 된다.
 */
@ConcurrencyTest
@ModelBChannels
class ModelBConcurrencyTest(
    @LocalServerPort private val port: Int,
    @Autowired private val fx: Fixtures,
    @Autowired private val json: JsonMapper,
    @Autowired private val mongoClient: MongoClient,
) : IntegrationTestBase() {

    private val api by lazy { ApiClient(port) }
    private val day = LocalDate.of(2026, 12, 24)

    private fun distribution(label: String, responses: List<ApiResponse>) =
        println("$label 응답 분포: ${responses.groupingBy { "${it.status} ${it.body.get("status")?.asString() ?: it.code}" }.eachCount().toSortedMap()}")

    private fun withRetry(random: Random, call: () -> ApiResponse): ApiResponse {
        var response = call()
        var attempt = 1
        while (response.status == 503 && attempt < 30) {
            Thread.sleep(random.nextLong(5, 50))
            response = call()
            attempt++
        }
        return response
    }

    private fun assertCheckerClean() {
        val report = IndependentChecker.run(mongoClient, mongoTemplate)
        report.violations.forEach { println("VIOLATION [${it.check}] ${it.key}: ${it.detail}") }
        assertThat(report.violations).isEmpty()
    }

    private fun count(status: ReservationStatus) = fx.reservations().count { it.status == status }

    @TestFactory
    fun `재고 10에 외부 확정 50건이 동시에 오면 CONFIRMED 10과 PENDING_REVIEW 40이고 중앙 재고는 넘치지 않는다`() =
        Stress.repeated("모델 B 50건", reset = ::데이터와_시계_초기화) { round ->
            fx.room("rt-1", day, days = 1, total = 10)
            val random = Random(50L + round)

            val responses = Concurrency.run(tasks = 50, threads = 50) { i ->
                val channel = if (i % 2 == 0) "airbnb" else "booking"
                val body = json.writeValueAsString(event(ext = "$channel-$round-$i", checkIn = day, checkOut = day.plusDays(1)))
                withRetry(random) { api.reservationEvent(channel, body, clock.instant().epochSecond) }
            }

            distribution("모델 B 50건", responses)
            assertThat(responses.map { it.status }).containsOnly(200)
            assertThat(count(ReservationStatus.CONFIRMED)).isEqualTo(10)
            assertThat(count(ReservationStatus.PENDING_REVIEW)).isEqualTo(40)
            assertThat(fx.day("rt-1", day)).extracting("held", "confirmed").containsExactly(0, 10)
            val ledger = mongoTemplate.findAll(InventoryLedgerEntry::class.java)
            assertThat(ledger).hasSize(10).allSatisfy { assertThat(it.transition).isEqualTo(LedgerTransition.SECURE) }
            val pendingIds = fx.reservations().filter { it.status == ReservationStatus.PENDING_REVIEW }.map { it.reservationId }.toSet()
            assertThat(mongoTemplate.findAll(ReviewItem::class.java).filter { it.type == ReviewType.MODEL_B_CONFLICT }.map { it.reservationId }.toSet())
                .isEqualTo(pendingIds)
            assertCheckerClean()
        }

    @TestFactory
    fun `모델 A HOLD와 모델 B 외부 확정이 같은 날짜에 섞여 몰려도 확정은 총재고를 넘지 않는다`() =
        Stress.repeated("모델 A·B 혼합", reset = ::데이터와_시계_초기화) { round ->
            fx.room("rt-1", day, days = 1, total = 10)
            val quoteId = fx.quote("rt-1", day, day.plusDays(1)).quoteId
            val random = Random(77L + round)

            val responses = Concurrency.run(tasks = 60, threads = 60) { i ->
                if (i % 2 == 0) {
                    val hold = withRetry(random) { api.hold("c1", "mix-$round-$i", quoteId) }
                    if (hold.status == 201) withRetry(random) { api.confirm(hold.text("reservationId")) } else hold
                } else {
                    val body = json.writeValueAsString(event(ext = "airbnb-mix-$round-$i", checkIn = day, checkOut = day.plusDays(1)))
                    withRetry(random) { api.reservationEvent("airbnb", body, clock.instant().epochSecond) }
                }
            }

            distribution("혼합", responses)
            assertThat(responses.map { it.status }.toSet()).isSubsetOf(200, 409)
            val modelB = fx.reservations().filter { it.channel == "airbnb" }
            assertThat(modelB).hasSize(30) // 외부 확정은 하나도 버리지 않는다
            assertThat(modelB.map { it.status }.toSet()).isSubsetOf(ReservationStatus.CONFIRMED, ReservationStatus.PENDING_REVIEW)
            assertThat(count(ReservationStatus.CONFIRMED)).isEqualTo(10)
            assertThat(fx.day("rt-1", day)).extracting("held", "confirmed").containsExactly(0, 10)
            assertCheckerClean()
        }
}
