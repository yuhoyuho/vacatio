package com.yuhoyuho.staygate.core.review

import com.mongodb.client.MongoClient
import com.yuhoyuho.staygate.contracts.channel.ExternalStatus
import com.yuhoyuho.staygate.core.inventory.InventoryLedgerEntry
import com.yuhoyuho.staygate.core.reservation.ReservationStatus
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

/** 리뷰 큐 경합 (실제 HTTP): 수용·거절 동시, 외부 취소·수용 동시. 어느 쪽이 이기든 최종 상태와 재고·원장이 맞아야 한다. */
@ConcurrencyTest
@ModelBChannels
class ReviewRaceTest(
    @LocalServerPort private val port: Int,
    @Autowired private val fx: Fixtures,
    @Autowired private val json: JsonMapper,
    @Autowired private val mongoClient: MongoClient,
) : IntegrationTestBase() {

    private val api by lazy { ApiClient(port) }
    private val day = LocalDate.of(2026, 12, 24)

    private fun send(ext: String, version: Long = 1, status: ExternalStatus = ExternalStatus.CONFIRMED): ApiResponse =
        api.reservationEvent("airbnb", json.writeValueAsString(event(ext = ext, version = version, status = status, checkIn = day, checkOut = day.plusDays(1))), clock.instant().epochSecond)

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

    /** 재고 1을 blocker가 확보 → target은 PENDING_REVIEW → blocker 외부 취소로 재고가 풀린 상태를 만든다. 항목 id를 돌려준다. */
    private fun pendingWithFreeStock(): String {
        fx.room("rt-1", day, days = 1, total = 1)
        send("blocker")
        assertThat(send("target").text("status")).isEqualTo("PENDING_REVIEW")
        send("blocker", version = 2, status = ExternalStatus.CANCELLED)
        return mongoTemplate.findAll(ReviewItem::class.java).single().id
    }

    private fun target() = fx.reservations().single { it.externalReservationId == "target" }

    private fun assertCheckerClean() {
        val report = IndependentChecker.run(mongoClient, mongoTemplate)
        report.violations.forEach { println("VIOLATION [${it.check}] ${it.key}: ${it.detail}") }
        assertThat(report.violations).isEmpty()
    }

    @TestFactory
    fun `수용과 거절이 동시에 오면 정확히 하나만 성공하고 상태와 재고가 그 결과와 맞는다`() =
        Stress.repeated("수용·거절 경합", reset = ::데이터와_시계_초기화) { round ->
            val id = pendingWithFreeStock()
            val random = Random(round.toLong())

            val responses = Concurrency.run(tasks = 2, threads = 2) { i ->
                withRetry(random) { api.admin("/admin/review-queue/$id/${if (i == 0) "accept" else "reject"}") }
            }

            println("수용·거절 응답: ${responses.map { "${it.status} ${it.code ?: "ok"}" }}")
            assertThat(responses.count { it.status == 200 }).isEqualTo(1)
            assertThat(responses.single { it.status != 200 }.code).isEqualTo("REVIEW_ALREADY_RESOLVED")
            val ledger = mongoTemplate.findAll(InventoryLedgerEntry::class.java).filter { it.reservationId == target().reservationId }
            when (responses[0].status) {
                200 -> {
                    assertThat(target().status).isEqualTo(ReservationStatus.CONFIRMED)
                    assertThat(ledger).hasSize(1)
                    assertThat(fx.day("rt-1", day).confirmed).isEqualTo(1)
                }
                else -> {
                    assertThat(target().status).isEqualTo(ReservationStatus.REJECTING)
                    assertThat(ledger).isEmpty()
                    assertThat(fx.day("rt-1", day).confirmed).isZero()
                }
            }
            assertCheckerClean()
        }

    @TestFactory
    fun `외부 취소와 수용이 동시에 오면 재고 이동은 0 또는 1회이고 최종은 CANCELLED에 재고 0이다`() =
        Stress.repeated("외부 취소·수용 경합", reset = ::데이터와_시계_초기화) { round ->
            val id = pendingWithFreeStock()
            val random = Random(100L + round)

            val responses = Concurrency.run(tasks = 2, threads = 2) { i ->
                withRetry(random) { if (i == 0) api.admin("/admin/review-queue/$id/accept") else send("target", version = 2, status = ExternalStatus.CANCELLED) }
            }

            println("외부 취소·수용 응답: ${responses.map { "${it.status} ${it.code ?: it.body.get("status")?.asString()}" }}")
            assertThat(responses[1].status).isEqualTo(200)
            assertThat(responses[0].status).isIn(200, 409)
            assertThat(target().status).isEqualTo(ReservationStatus.CANCELLED)
            assertThat(fx.day("rt-1", day)).extracting("held", "confirmed").containsExactly(0, 0)
            val transitions = mongoTemplate.findAll(InventoryLedgerEntry::class.java).filter { it.reservationId == target().reservationId }.map { it.transition.name }
            // 수용이 먼저면 SECURE → 외부 취소가 CANCEL로 돌려준다. 외부 취소가 먼저면 원장이 없다
            assertThat(transitions).isIn(emptyList<String>(), listOf("SECURE", "CANCEL"))
            assertThat(transitions.isNotEmpty()).isEqualTo(responses[0].status == 200)
            assertCheckerClean()
        }
}
