package com.yuhoyuho.staygate.core.reservation

import com.yuhoyuho.staygate.core.common.error.ErrorCode
import com.yuhoyuho.staygate.core.common.error.StayGateException
import com.yuhoyuho.staygate.core.quote.RateOperations
import com.yuhoyuho.staygate.core.support.Fixtures
import com.yuhoyuho.staygate.core.support.IntegrationTest
import com.yuhoyuho.staygate.core.support.IntegrationTestBase
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import java.time.Duration
import java.time.LocalDate

/** PLAN 5.6: HOLD의 객실 타입·숙박일·수량은 Quote에서만 가져오고, 다르면 422, 만료면 409. */
@IntegrationTest
class HoldQuoteValidationTest(
    @Autowired private val holds: HoldService,
    @Autowired private val rates: RateOperations,
    @Autowired private val fx: Fixtures,
) : IntegrationTestBase() {

    private val roomType = "deluxe"
    private val checkIn = LocalDate.of(2026, 12, 24)
    private val checkOut = LocalDate.of(2026, 12, 26)
    private lateinit var quoteId: String

    @BeforeEach
    fun 견적_준비() {
        fx.room(roomType, checkIn, days = 2, total = 5, price = 100_000)
        fx.room("suite", checkIn, days = 2, total = 5, price = 300_000)
        quoteId = fx.quote(roomType, checkIn, checkOut).quoteId
    }

    private fun command(key: String = "k1", roomTypeId: String? = null, checkIn: LocalDate? = null, checkOut: LocalDate? = null, quantity: Int? = null) =
        HoldCommand("c1", key, quoteId, roomTypeId, checkIn, checkOut, quantity)

    private fun assertRejected(code: ErrorCode, command: HoldCommand) {
        assertThatThrownBy { holds.hold(command) }
            .isInstanceOfSatisfying(StayGateException::class.java) { assertThat(it.code).isEqualTo(code) }
        assertThat(fx.reservations()).isEmpty()
        assertThat(fx.day(roomType, checkIn).held).isZero()
        assertThat(fx.ledger(roomType)).isEmpty()
    }

    @Test
    fun `Quote와 다른 객실 타입·체크인·체크아웃·수량으로 HOLD하면 422 QUOTE_MISMATCH다`() {
        assertRejected(ErrorCode.QUOTE_MISMATCH, command(roomTypeId = "suite"))
        assertRejected(ErrorCode.QUOTE_MISMATCH, command(checkIn = checkIn.plusDays(1)))
        assertRejected(ErrorCode.QUOTE_MISMATCH, command(checkOut = checkOut.plusDays(1)))
        assertRejected(ErrorCode.QUOTE_MISMATCH, command(quantity = 2))
    }

    @Test
    fun `요청 필드가 Quote와 같으면 함께 보내도 HOLD된다`() {
        val result = holds.hold(command(roomTypeId = roomType, checkIn = checkIn, checkOut = checkOut, quantity = 1))

        assertThat(result.body.status).isEqualTo(ReservationStatus.HOLD)
    }

    @Test
    fun `만료된 Quote로 HOLD하면 409 QUOTE_EXPIRED다`() {
        clock.advance(Duration.ofMinutes(15)) // expiresAt == now → 만료

        assertRejected(ErrorCode.QUOTE_EXPIRED, command())
    }

    @Test
    fun `없는 Quote로 HOLD하면 404 QUOTE_NOT_FOUND다`() {
        assertRejected(ErrorCode.QUOTE_NOT_FOUND, HoldCommand("c1", "k1", "no-such-quote"))
    }

    @Test
    fun `견적 뒤에 요금이 바뀌어도 예약 금액은 견적 가격으로 고정된다`() {
        rates.seed(roomType, checkIn, 999_000, version = 2, effectiveFrom = clock.instant().minusSeconds(1))

        val result = holds.hold(command())

        assertThat(result.body.priceSnapshot.total).isEqualTo(200_000L)
    }

    @Test
    fun `만료 전의 같은 Quote는 여러 HOLD에 재사용할 수 있다`() {
        holds.hold(command(key = "k1"))
        holds.hold(command(key = "k2"))

        assertThat(fx.reservations()).hasSize(2)
        assertThat(fx.day(roomType, checkIn).held).isEqualTo(2)
    }
}
