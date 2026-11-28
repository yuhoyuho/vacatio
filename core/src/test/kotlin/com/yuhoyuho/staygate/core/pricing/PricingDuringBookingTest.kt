package com.yuhoyuho.staygate.core.pricing

import com.mongodb.client.MongoClient
import com.yuhoyuho.staygate.core.quote.Quote
import com.yuhoyuho.staygate.core.quote.RateOperations
import com.yuhoyuho.staygate.core.quote.RateSource
import com.yuhoyuho.staygate.core.quote.RateVersion
import com.yuhoyuho.staygate.core.reservation.ReservationStatus
import com.yuhoyuho.staygate.core.support.ApiClient
import com.yuhoyuho.staygate.core.support.ApiResponse
import com.yuhoyuho.staygate.core.support.Concurrency
import com.yuhoyuho.staygate.core.support.ConcurrencyTest
import com.yuhoyuho.staygate.core.support.Fixtures
import com.yuhoyuho.staygate.core.support.IndependentChecker
import com.yuhoyuho.staygate.core.support.IntegrationTestBase
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.batch.core.BatchStatus
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.data.mongodb.core.query.Criteria
import org.springframework.data.mongodb.core.query.Query
import org.springframework.test.context.TestPropertySource
import java.time.Duration
import java.time.LocalDate
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.random.Random

/**
 * PLAN 6절 Phase 5: 가격 배치가 도는 동안 예약 500건 → 스냅샷 = 사용한 견적의 가격·요금 버전 100%.
 * 비교 기준은 현재 DB 가격이 아니라 견적이다 (ADR 0014 P-10).
 * - 예약: 실제 HTTP(견적 → HOLD → 확정), 16스레드, 1~3박, 503은 클라이언트가 다시 보낸다
 * - 그동안 배치를 trigger를 바꿔 계속 돌리고(항목당 20ms 지연으로 실행 하나가 길어진다) 운영자 요금 변경도 섞는다
 */
@ConcurrencyTest
@TestPropertySource(properties = ["staygate.pricing.item-delay=20ms"])
class PricingDuringBookingTest(
    @LocalServerPort private val port: Int,
    @Autowired private val fx: Fixtures,
    @Autowired private val runner: PricingRunner,
    @Autowired private val rates: RateOperations,
    @Autowired private val mongoClient: MongoClient,
) : IntegrationTestBase() {

    private val api by lazy { ApiClient(port) }
    private val start = LocalDate.of(2026, 12, 1)
    private val roomTypes = listOf("rt-a", "rt-b")
    private val days = 10

    private val retried = java.util.concurrent.atomic.AtomicInteger()

    /** 503(쓰기 충돌 재시도 소진)은 클라이언트가 다시 보낸다. 날짜 20개에 HOLD가 몰리므로 충돌이 잦다 → 횟수를 기록한다. */
    private fun withClientRetry(random: Random, call: () -> ApiResponse): ApiResponse {
        var response = call()
        var attempt = 1
        while (response.status == 503 && attempt < 30) {
            retried.incrementAndGet()
            Thread.sleep(random.nextLong(10, 100))
            response = call()
            attempt++
        }
        return response
    }

    @Test
    fun `가격 배치와 운영자 요금 변경이 도는 동안 예약 500건의 스냅샷은 모두 사용한 견적과 같다`() {
        roomTypes.forEach { fx.room(it, start, days = days, total = 80, price = 100_000) }
        val running = AtomicBoolean(true)
        val runs = CopyOnWriteArrayList<PricingRunView>()
        val batch = thread(name = "pricing-loop") {
            var n = 0
            while (running.get()) runs += runner.run(start, trigger = "load-${n++}", horizonDays = days)
        }
        val manual = thread(name = "manual-rate-loop") {
            val random = Random(7)
            while (running.get()) {
                rates.append(roomTypes.random(random), start.plusDays(random.nextLong(days.toLong())), 90_000L + random.nextLong(0, 30) * 1_000, RateSource.MANUAL)
                Thread.sleep(50)
            }
        }

        val quoteOf = Concurrency.run(tasks = 500, threads = 16, timeout = Duration.ofMinutes(5)) { i ->
            val random = Random(i)
            val checkIn = start.plusDays(random.nextLong(0, (days - 2).toLong()))
            val quote = api.quote(roomTypes[i % 2], checkIn.toString(), checkIn.plusDays(random.nextLong(1, 4)).toString())
            check(quote.status == 201) { "견적 실패 ${quote.status} ${quote.body}" }
            val hold = withClientRetry(random) { api.hold("c1", "load-$i", quote.text("quoteId")) }
            check(hold.status == 201) { "HOLD 실패 ${hold.status} ${hold.body}" }
            val confirm = withClientRetry(random) { api.confirm(hold.text("reservationId")) }
            check(confirm.status == 200) { "확정 실패 ${confirm.status} ${confirm.body}" }
            hold.text("reservationId") to quote.text("quoteId")
        }.toMap()
        running.set(false)
        batch.join()
        manual.join()

        // 배치가 실제로 겹쳐 돌았고 가격이 바뀌었다
        val batchVersions = mongoTemplate.count(Query(Criteria.where("source").`is`(RateSource.BATCH.name)), RateVersion::class.java)
        println("배치 실행 ${runs.size}회 (쓴 건수 ${runs.sumOf { it.writeCount }}), BATCH 버전 $batchVersions, 클라이언트 503 재전송 ${retried.get()}회")
        assertThat(runs).hasSizeGreaterThanOrEqualTo(3)
        assertThat(runs).allSatisfy { assertThat(it.status).isEqualTo(BatchStatus.COMPLETED) }
        assertThat(batchVersions).isPositive()

        // 예약 500건 전부: 스냅샷 = 사용한 견적 (DB 직접 대조)
        val reservations = fx.reservations()
        assertThat(reservations).hasSize(500)
        assertThat(reservations).allSatisfy { r ->
            assertThat(r.status).isEqualTo(ReservationStatus.CONFIRMED)
            assertThat(r.quoteId).isEqualTo(quoteOf[r.reservationId])
            val quote = mongoTemplate.findById(r.quoteId!!, Quote::class.java)!!
            assertThat(r.priceSnapshot.nightlyPrices).isEqualTo(quote.nightlyPrices)
            assertThat(r.priceSnapshot.total).isEqualTo(quote.total)
            assertThat(r.priceSnapshot.rateVersionIds).isEqualTo(quote.nightlyPrices.map { it.rateVersionId })
        }
        // 현재 가격과 비교했다면 다르게 판정됐을 예약이 있다 = 기준이 견적이라는 것이 의미 있는 조건이었다
        val repriced = reservations.count { r ->
            val current = rates.current(r.roomTypeId, r.nights.map(LocalDate::parse))
            r.priceSnapshot.nightlyPrices.any { current[LocalDate.parse(it.date)]!!.id != it.rateVersionId }
        }
        println("예약 뒤 가격이 바뀐 예약 $repriced / ${reservations.size}")
        assertThat(repriced).isPositive()

        // 마지막 판정은 독립 검사기 전체 (재고·원장·가격 스냅샷·요금 버전 중복)
        val report = IndependentChecker.run(mongoClient, mongoTemplate)
        report.violations.forEach { println("VIOLATION [${it.check}] ${it.key}: ${it.detail}") }
        assertThat(report.violations).isEmpty()
    }
}
