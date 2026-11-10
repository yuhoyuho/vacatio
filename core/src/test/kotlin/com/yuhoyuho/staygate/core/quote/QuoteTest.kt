package com.yuhoyuho.staygate.core.quote

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.LocalDate

class QuoteTest {

    private val expiresAt = Instant.parse("2026-12-01T03:15:00Z")
    private val quote = Quote(
        quoteId = "q1",
        roomTypeId = "deluxe",
        checkIn = "2026-12-24",
        checkOut = "2026-12-25",
        quantity = 1,
        nightlyPrices = listOf(NightlyPrice("2026-12-24", 100_000, "rv1")),
        total = 100_000,
        expiresAt = expiresAt,
        createdAt = expiresAt.minusSeconds(900),
    )

    @Test
    fun `만료 시각 이전이면 유효하고 만료 시각과 같거나 지나면 만료다`() {
        assertThat(quote.isExpired(expiresAt.minusMillis(1))).isFalse()
        assertThat(quote.isExpired(expiresAt)).isTrue()
        assertThat(quote.isExpired(expiresAt.plusSeconds(1))).isTrue()
    }

    @Test
    fun `숙박일은 저장된 문자열에서 되돌린다`() {
        assertThat(quote.checkInDate()).isEqualTo(LocalDate.of(2026, 12, 24))
        assertThat(quote.checkOutDate()).isEqualTo(LocalDate.of(2026, 12, 25))
    }
}
