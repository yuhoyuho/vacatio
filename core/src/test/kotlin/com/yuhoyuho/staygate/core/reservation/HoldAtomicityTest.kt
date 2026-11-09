package com.yuhoyuho.staygate.core.reservation

import com.yuhoyuho.staygate.core.common.error.ErrorCode
import com.yuhoyuho.staygate.core.common.error.StayGateException
import com.yuhoyuho.staygate.core.inventory.InventoryOperations
import com.yuhoyuho.staygate.core.inventory.LedgerTransition
import com.yuhoyuho.staygate.core.outbox.AggregateType
import com.yuhoyuho.staygate.core.support.Fixtures
import com.yuhoyuho.staygate.core.support.IntegrationTest
import com.yuhoyuho.staygate.core.support.IntegrationTestBase
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.bson.Document
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import java.time.Duration
import java.time.LocalDate

/** PLAN 5.1: HOLD 생성 = 단일 Mongo 트랜잭션. 한 날짜라도 안 되면 전 날짜 롤백. */
@IntegrationTest
class HoldAtomicityTest(
    @Autowired private val holds: HoldService,
    @Autowired private val inventory: InventoryOperations,
    @Autowired private val fx: Fixtures,
) : IntegrationTestBase() {

    private val roomType = "deluxe"
    private val checkIn = LocalDate.of(2026, 12, 24)
    private val checkOut = LocalDate.of(2026, 12, 27)

    private fun command(quoteId: String, key: String = "k1") = HoldCommand(clientId = "c1", idempotencyKey = key, quoteId = quoteId)

    @Test
    fun `성공하면 모든 숙박일 held가 1씩 늘고 숙박일 수만큼 원장과 Outbox가 남는다`() {
        fx.room(roomType, checkIn, days = 3, total = 5, price = 100_000)
        val quote = fx.quote(roomType, checkIn, checkOut)

        val result = holds.hold(command(quote.quoteId)).body

        assertThat(result.status).isEqualTo(ReservationStatus.HOLD)
        assertThat(result.version).isEqualTo(1L)
        assertThat(result.expiresAt).isEqualTo(clock.instant().plus(Duration.ofMinutes(10)))
        assertThat(result.priceSnapshot.total).isEqualTo(300_000L)
        assertThat(result.priceSnapshot.rateVersionIds).isEqualTo(quote.nightlyPrices.map { it.rateVersionId })

        fx.dates(checkIn, checkOut).forEach { date ->
            assertThat(fx.day(roomType, LocalDate.parse(date))).extracting("held", "confirmed", "version").containsExactly(1, 0, 1L)
        }
        assertThat(fx.ledger(roomType)).hasSize(3).allSatisfy {
            assertThat(it.transition).isEqualTo(LedgerTransition.HOLD)
            assertThat(it.reservationId).isEqualTo(result.reservationId)
        }

        val outbox = fx.outbox()
        assertThat(outbox.filter { it.aggregateType == AggregateType.RESERVATION }.map { it.aggregateKey to it.aggregateVersion })
            .containsExactly(result.reservationId to 1L)
        assertThat(outbox.filter { it.aggregateType == AggregateType.INVENTORY }.map { it.aggregateKey })
            .containsExactlyInAnyOrder("$roomType:2026-12-24", "$roomType:2026-12-25", "$roomType:2026-12-26")

        val stored = fx.reservations().single()
        assertThat(stored.nights).containsExactly("2026-12-24", "2026-12-25", "2026-12-26")
        assertThat(stored.source).isEqualTo(ReservationSource.API)
        assertThat(stored.creationKey).isEqualTo("k1")
    }

    @Test
    fun `3박 중 마지막 날만 매진이면 앞의 이틀 차감도 롤백된다`() {
        fx.room(roomType, checkIn, days = 3, total = 1)
        inventory.hold(roomType, LocalDate.of(2026, 12, 26), "other", clock.instant()) // 마지막 날 1실을 다른 예약이 차지
        val quote = fx.quote(roomType, checkIn, checkOut)

        assertThatThrownBy { holds.hold(command(quote.quoteId)) }
            .isInstanceOfSatisfying(StayGateException::class.java) { assertThat(it.code).isEqualTo(ErrorCode.SOLD_OUT) }

        assertThat(fx.day(roomType, LocalDate.of(2026, 12, 24))).extracting("held", "version").containsExactly(0, 0L)
        assertThat(fx.day(roomType, LocalDate.of(2026, 12, 25))).extracting("held", "version").containsExactly(0, 0L)
        assertThat(fx.day(roomType, LocalDate.of(2026, 12, 26))).extracting("held", "version").containsExactly(1, 1L)
        assertThat(fx.ledger(roomType).map { it.reservationId }).containsExactly("other")
        assertThat(fx.reservations()).isEmpty()
        assertThat(fx.outbox().filter { it.aggregateType == AggregateType.RESERVATION }).isEmpty()
    }

    @Test
    fun `재고 문서가 없는 날짜가 끼어 있으면 SOLD_OUT이고 부분 차감은 없다`() {
        fx.room(roomType, checkIn, days = 3, total = 5)
        mongoTemplate.getCollection("inventory_days").deleteOne(Document(mapOf("roomTypeId" to roomType, "date" to "2026-12-25")))
        val quote = fx.quote(roomType, checkIn, checkOut)

        assertThatThrownBy { holds.hold(command(quote.quoteId)) }
            .isInstanceOfSatisfying(StayGateException::class.java) { assertThat(it.code).isEqualTo(ErrorCode.SOLD_OUT) }

        assertThat(fx.day(roomType, checkIn).held).isZero()
        assertThat(fx.ledger(roomType)).isEmpty()
    }

    @Test
    fun `재고 차감 뒤 단계에서 실패하면 예약·재고·원장·Outbox 모두 남지 않는다`() {
        fx.room(roomType, checkIn, days = 3, total = 5)
        val quote = fx.quote(roomType, checkIn, checkOut)
        // 마지막 날의 원장 version 1을 미리 넣어 두면, 앞의 이틀을 차감한 뒤 마지막 날 원장 기록에서 중복 키로 실패한다
        mongoTemplate.getCollection("inventory_ledger").insertOne(
            Document(mapOf("roomTypeId" to roomType, "date" to "2026-12-26", "version" to 1L, "reservationId" to "planted")),
        )

        assertThatThrownBy { holds.hold(command(quote.quoteId, key = "k1")) }

        fx.dates(checkIn, checkOut).forEach { date ->
            assertThat(fx.day(roomType, LocalDate.parse(date))).extracting("held", "version").containsExactly(0, 0L)
        }
        assertThat(mongoTemplate.getCollection("inventory_ledger").countDocuments()).isEqualTo(1) // 심어 둔 1건만
        assertThat(fx.outbox()).isEmpty()
        assertThat(fx.reservations()).isEmpty()
        assertThat(mongoTemplate.getCollection("idempotency_records").countDocuments()).isZero()
    }
}
