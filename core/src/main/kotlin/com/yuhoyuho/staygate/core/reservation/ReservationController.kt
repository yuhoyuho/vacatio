package com.yuhoyuho.staygate.core.reservation

import com.yuhoyuho.staygate.core.common.error.ErrorCode
import com.yuhoyuho.staygate.core.common.error.StayGateException
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RestController
import java.time.LocalDate

data class HoldRequest(
    val quoteId: String,
    val roomTypeId: String? = null,
    val checkIn: LocalDate? = null,
    val checkOut: LocalDate? = null,
    val quantity: Int? = null,
)

/**
 * 예약 API (구현 명세 4절). 인증은 MVP 범위 밖이라 X-Client-Id를 클라이언트 식별자로 신뢰한다 (README에 한계로 명시).
 */
@RestController
class ReservationController(
    private val holds: HoldService,
    private val transitions: TransitionService,
    private val reservations: ReservationStore,
) {

    /** 이미 CONFIRMED면 200 + 현재 상태(no-op). 만료 시각이 지났으면 409 HOLD_EXPIRED. */
    @PostMapping("/reservations/{reservationId}/confirm")
    fun confirm(@PathVariable reservationId: String): ReservationResponse = transitions.confirm(reservationId)

    /** 이미 CANCELLED면 200 + 현재 상태(no-op). 재고 반환은 정확히 한 번. */
    @PostMapping("/reservations/{reservationId}/cancel")
    fun cancel(@PathVariable reservationId: String): ReservationResponse = transitions.cancel(reservationId)

    @PostMapping("/reservations/holds")
    fun hold(
        @RequestHeader(CLIENT_ID, required = false) clientId: String?,
        @RequestHeader(IDEMPOTENCY_KEY, required = false) idempotencyKey: String?,
        @RequestBody request: HoldRequest,
    ): ResponseEntity<ReservationResponse> {
        if (clientId.isNullOrBlank() || idempotencyKey.isNullOrBlank()) {
            throw StayGateException(ErrorCode.IDEMPOTENCY_KEY_REQUIRED, "$CLIENT_ID 와 $IDEMPOTENCY_KEY 헤더가 필요합니다")
        }
        val result = holds.hold(
            HoldCommand(clientId, idempotencyKey, request.quoteId, request.roomTypeId, request.checkIn, request.checkOut, request.quantity),
        )
        return ResponseEntity.status(result.status).body(result.body)
    }

    @GetMapping("/reservations/{reservationId}")
    fun get(@PathVariable reservationId: String): ReservationResponse =
        reservations.find(reservationId)?.let(ReservationResponse::of)
            ?: throw StayGateException(ErrorCode.RESERVATION_NOT_FOUND, "예약이 없습니다 reservationId=$reservationId")

    companion object {
        const val CLIENT_ID = "X-Client-Id"
        const val IDEMPOTENCY_KEY = "Idempotency-Key"
    }
}
