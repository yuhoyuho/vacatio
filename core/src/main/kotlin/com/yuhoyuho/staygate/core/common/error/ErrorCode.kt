package com.yuhoyuho.staygate.core.common.error

import org.springframework.http.HttpStatus

/**
 * API 오류 코드. 응답의 ProblemDetail `code` 속성으로 나간다 (구현 명세 4절).
 * 매진(409 SOLD_OUT)과 충돌 재시도 소진(503 RETRY_LATER)은 반드시 구분한다 (PLAN 5.1).
 */
enum class ErrorCode(val status: HttpStatus) {
    SOLD_OUT(HttpStatus.CONFLICT),
    RETRY_LATER(HttpStatus.SERVICE_UNAVAILABLE),
    QUOTE_NOT_FOUND(HttpStatus.NOT_FOUND),
    QUOTE_EXPIRED(HttpStatus.CONFLICT),
    QUOTE_MISMATCH(HttpStatus.UNPROCESSABLE_CONTENT),
    QUANTITY_NOT_SUPPORTED(HttpStatus.UNPROCESSABLE_CONTENT),
    RATE_NOT_FOUND(HttpStatus.NOT_FOUND),
    INVALID_REQUEST(HttpStatus.BAD_REQUEST),
    IDEMPOTENCY_KEY_REUSED(HttpStatus.UNPROCESSABLE_CONTENT),
    IDEMPOTENCY_KEY_REQUIRED(HttpStatus.BAD_REQUEST),
    RESERVATION_NOT_FOUND(HttpStatus.NOT_FOUND),
    HOLD_EXPIRED(HttpStatus.CONFLICT),
    INVALID_TRANSITION(HttpStatus.CONFLICT),

    // 채널 수신 API (구현 명세 6절)
    INVALID_SIGNATURE(HttpStatus.UNAUTHORIZED),
    UNKNOWN_CHANNEL(HttpStatus.NOT_FOUND),

    // 모델 B·리뷰 큐·운영자 API (ADR 0012)
    CHANNEL_MODEL_MISMATCH(HttpStatus.CONFLICT),
    STAY_CHANGE_NOT_SUPPORTED(HttpStatus.UNPROCESSABLE_CONTENT),
    REVIEW_NOT_FOUND(HttpStatus.NOT_FOUND),
    REVIEW_ALREADY_RESOLVED(HttpStatus.CONFLICT),
    REVIEW_TYPE_MISMATCH(HttpStatus.CONFLICT),
    DELIVERY_NOT_FOUND(HttpStatus.NOT_FOUND),
    DELIVERY_IN_FLIGHT(HttpStatus.CONFLICT),
    NOTHING_TO_RETRY(HttpStatus.CONFLICT),
    ADMIN_UNAUTHORIZED(HttpStatus.UNAUTHORIZED),
}
