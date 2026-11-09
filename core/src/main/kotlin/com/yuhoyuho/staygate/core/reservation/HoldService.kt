package com.yuhoyuho.staygate.core.reservation

import com.yuhoyuho.staygate.core.common.error.ErrorCode
import com.yuhoyuho.staygate.core.common.error.StayGateException
import com.yuhoyuho.staygate.core.common.tx.TxRunner
import com.yuhoyuho.staygate.core.inventory.InventoryOperations
import com.yuhoyuho.staygate.core.inventory.StayDates
import com.yuhoyuho.staygate.core.outbox.OutboxWriter
import com.yuhoyuho.staygate.core.quote.Quote
import com.yuhoyuho.staygate.core.quote.QuoteService
import org.springframework.beans.factory.annotation.Value
import org.springframework.data.mongodb.core.MongoTemplate
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** HOLD 요청. 객실 타입·숙박일·수량은 Quote에서 가져오고, 요청에 함께 오면 Quote와 같은지만 본다 (PLAN 5.6). */
data class HoldCommand(
    val clientId: String,
    val idempotencyKey: String,
    val quoteId: String,
    val roomTypeId: String? = null,
    val checkIn: LocalDate? = null,
    val checkOut: LocalDate? = null,
    val quantity: Int? = null,
)

data class ReservationResponse(
    val reservationId: String,
    val status: ReservationStatus,
    val roomTypeId: String,
    val checkIn: String,
    val checkOut: String,
    val quantity: Int,
    val quoteId: String?,
    val priceSnapshot: PriceSnapshot,
    val expiresAt: Instant?,
    val version: Long,
) {
    companion object {
        fun of(r: Reservation) = ReservationResponse(
            r.reservationId, r.status, r.roomTypeId, r.checkIn, r.checkOut, r.quantity, r.quoteId, r.priceSnapshot, r.expiresAt, r.version,
        )
    }
}

/** HTTP 상태와 본문. 멱등 재전송이면 처음 응답을 그대로 돌려준다 (U5). */
data class HoldResult(val status: HttpStatus, val body: ReservationResponse)

/**
 * 여러 날짜 원자적 HOLD (PLAN 5.1, 구현 명세 5.2). 전 과정이 TxRunner의 트랜잭션 하나다.
 * Quote 검증 → 숙박일 오름차순 조건부 차감(한 날짜라도 실패하면 SOLD_OUT으로 전체 롤백) → 예약 생성 → Outbox.
 */
@Service
class HoldService(
    private val txRunner: TxRunner,
    private val mongoTemplate: MongoTemplate,
    private val quotes: QuoteService,
    private val inventory: InventoryOperations,
    private val outbox: OutboxWriter,
    private val clock: Clock,
    @Value("\${staygate.reservation.hold-ttl:10m}") private val holdTtl: Duration,
) {

    fun hold(command: HoldCommand): HoldResult {
        val reservation = txRunner.run(OPERATION) { holdInTransaction(command) }
        return HoldResult(HttpStatus.CREATED, ReservationResponse.of(reservation))
    }

    private fun holdInTransaction(command: HoldCommand): Reservation {
        val now = clock.instant()
        val quote = quotes.find(command.quoteId)
            ?: throw StayGateException(ErrorCode.QUOTE_NOT_FOUND, "견적이 없습니다 quoteId=${command.quoteId}")
        if (quote.isExpired(now)) throw StayGateException(ErrorCode.QUOTE_EXPIRED, "견적이 만료되었습니다. 다시 견적을 받으세요")
        requireMatches(command, quote)

        val reservationId = UUID.randomUUID().toString()
        // 오름차순: 여러 요청이 같은 날짜들을 같은 순서로 잡게 해 충돌 범위를 줄인다
        val nights = StayDates.nights(quote.checkInDate(), quote.checkOutDate())
        nights.forEach { night ->
            if (!inventory.hold(quote.roomTypeId, night, reservationId, now)) {
                throw StayGateException(ErrorCode.SOLD_OUT, "매진입니다 roomTypeId=${quote.roomTypeId} date=$night")
            }
        }

        val reservation = mongoTemplate.insert(
            Reservation(
                reservationId = reservationId,
                source = ReservationSource.API,
                clientId = command.clientId,
                creationKey = command.idempotencyKey,
                roomTypeId = quote.roomTypeId,
                checkIn = quote.checkIn,
                checkOut = quote.checkOut,
                nights = nights.map(StayDates::key),
                quantity = quote.quantity,
                quoteId = quote.quoteId,
                priceSnapshot = PriceSnapshot(quote.nightlyPrices, quote.total, quote.nightlyPrices.map { it.rateVersionId }),
                status = ReservationStatus.HOLD,
                expiresAt = now.plus(holdTtl),
                version = 1,
                createdAt = now,
                updatedAt = now,
            ),
        )
        outbox.reservation(reservation.reservationId, reservation.version, reservation.status.name, now)
        return reservation
    }

    private fun requireMatches(command: HoldCommand, quote: Quote) {
        val mismatches = listOfNotNull(
            "roomTypeId".takeIf { command.roomTypeId != null && command.roomTypeId != quote.roomTypeId },
            "checkIn".takeIf { command.checkIn != null && command.checkIn != quote.checkInDate() },
            "checkOut".takeIf { command.checkOut != null && command.checkOut != quote.checkOutDate() },
            "quantity".takeIf { command.quantity != null && command.quantity != quote.quantity },
        )
        if (mismatches.isNotEmpty()) {
            throw StayGateException(ErrorCode.QUOTE_MISMATCH, "요청이 견적과 다릅니다: ${mismatches.joinToString()}")
        }
    }

    companion object {
        const val OPERATION = "hold"
    }
}
