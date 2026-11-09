package com.yuhoyuho.staygate.core.quote

import com.yuhoyuho.staygate.core.common.error.ErrorCode
import com.yuhoyuho.staygate.core.common.error.StayGateException
import com.yuhoyuho.staygate.core.support.IntegrationTest
import com.yuhoyuho.staygate.core.support.IntegrationTestBase
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.data.mongodb.core.query.Query
import java.time.Duration
import java.time.LocalDate

@IntegrationTest
class QuoteServiceTest(
    @Autowired private val quotes: QuoteService,
    @Autowired private val rates: RateOperations,
) : IntegrationTestBase() {

    private val roomType = "deluxe"
    private val checkIn = LocalDate.of(2026, 12, 24)
    private val checkOut = LocalDate.of(2026, 12, 27)

    private fun assertCode(code: ErrorCode, block: () -> Unit) =
        assertThatThrownBy(block).isInstanceOfSatisfying(StayGateException::class.java) { assertThat(it.code).isEqualTo(code) }

    @Test
    fun `숙박일마다 최신 요금으로 견적을 만들고 합계를 계산한다`() {
        rates.seed(roomType, checkIn, 100_000)
        rates.seed(roomType, checkIn.plusDays(1), 120_000)
        rates.seed(roomType, checkIn.plusDays(2), 110_000)

        val quote = quotes.issue(QuoteRequest(roomType, checkIn, checkOut, quantity = null))

        assertThat(quote.nightlyPrices.map { it.date to it.price }).containsExactly(
            "2026-12-24" to 100_000L,
            "2026-12-25" to 120_000L,
            "2026-12-26" to 110_000L,
        )
        assertThat(quote.total).isEqualTo(330_000L)
        assertThat(quote.quantity).isEqualTo(1)
        assertThat(quote.expiresAt).isEqualTo(clock.instant().plus(Duration.ofMinutes(15)))
        assertThat(quote.nightlyPrices.map { it.rateVersionId }).doesNotHaveDuplicates()
        assertThat(quotes.find(quote.quoteId)).isEqualTo(quote)
    }

    @Test
    fun `같은 날짜에 요금 버전이 여러 개면 적용 시작된 것 중 가장 높은 버전을 쓴다`() {
        val now = clock.instant()
        rates.seed(roomType, checkIn, 100_000, version = 1, effectiveFrom = now.minus(Duration.ofDays(2)))
        rates.seed(roomType, checkIn, 130_000, version = 2, effectiveFrom = now.minus(Duration.ofDays(1)))
        rates.seed(roomType, checkIn, 999_000, version = 3, effectiveFrom = now.plus(Duration.ofDays(1)))

        val quote = quotes.issue(QuoteRequest(roomType, checkIn, checkIn.plusDays(1), quantity = 1))

        assertThat(quote.total).isEqualTo(130_000L)
    }

    @Test
    fun `요금이 없는 날짜가 하나라도 있으면 RATE_NOT_FOUND이고 견적을 저장하지 않는다`() {
        rates.seed(roomType, checkIn, 100_000)

        assertCode(ErrorCode.RATE_NOT_FOUND) { quotes.issue(QuoteRequest(roomType, checkIn, checkOut, quantity = 1)) }

        assertThat(mongoTemplate.count(Query(), Quote::class.java)).isZero()
    }

    @Test
    fun `수량이 1이 아니면 QUANTITY_NOT_SUPPORTED다`() {
        assertCode(ErrorCode.QUANTITY_NOT_SUPPORTED) { quotes.issue(QuoteRequest(roomType, checkIn, checkOut, quantity = 2)) }
    }

    @Test
    fun `체크아웃이 체크인보다 늦지 않으면 INVALID_REQUEST다`() {
        assertCode(ErrorCode.INVALID_REQUEST) { quotes.issue(QuoteRequest(roomType, checkIn, checkIn, quantity = 1)) }
    }
}
