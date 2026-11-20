package com.yuhoyuho.staygate.core.channel

import com.yuhoyuho.staygate.contracts.ChannelSignature
import com.yuhoyuho.staygate.contracts.channel.ChannelHoldRequest
import com.yuhoyuho.staygate.contracts.channel.ChannelModel
import com.yuhoyuho.staygate.core.common.error.ErrorCode
import com.yuhoyuho.staygate.core.common.error.StayGateException
import com.yuhoyuho.staygate.core.reservation.HoldCommand
import com.yuhoyuho.staygate.core.reservation.HoldService
import com.yuhoyuho.staygate.core.reservation.Reservation
import com.yuhoyuho.staygate.core.reservation.ReservationResponse
import com.yuhoyuho.staygate.core.reservation.ReservationStore
import com.yuhoyuho.staygate.core.reservation.TransitionService
import io.micrometer.core.instrument.MeterRegistry
import jakarta.servlet.http.HttpServletRequest
import org.slf4j.LoggerFactory
import org.springframework.http.ResponseEntity
import org.springframework.stereotype.Component
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import tools.jackson.databind.json.JsonMapper
import java.time.Clock
import java.time.LocalDate

/**
 * 유형 1 채널 요청 서명 검증 (구현 명세 6절). 서명 대상은 `"{t}.{METHOD}.{요청 경로}.{본문}"`이고 경로는 쿼리 문자열을 뺀 URI다.
 * 실패 로그에는 채널과 사유만 남긴다 (비밀키·서명 원문 금지).
 */
@Component
class ChannelSignatureVerifier(private val properties: ChannelProperties, private val clock: Clock, private val meterRegistry: MeterRegistry) {

    /** 지표 태그용 채널 이름. 설정에 없는 이름은 "unknown"으로 묶는다 (인증 전 경로 값이라 그대로 쓰면 시계열이 끝없이 늘어난다). */
    fun metricTag(channel: String): String = if (channel in properties.names) channel else "unknown"

    fun verify(channel: String, request: HttpServletRequest, body: String, header: String?) {
        if (channel !in properties.names) throw StayGateException(ErrorCode.UNKNOWN_CHANNEL, "알 수 없는 채널입니다: $channel")
        val result = ChannelSignature.verify(properties.secret(channel), header, request.method, request.requestURI, body, clock.instant().epochSecond)
        if (result != ChannelSignature.Verification.VALID) {
            meterRegistry.counter("staygate.channel.requests", "channel", channel, "operation", "signature", "outcome", result.name.lowercase()).increment()
            log.warn("채널 서명 거절 channel={} reason={}", channel, result)
            throw StayGateException(ErrorCode.INVALID_SIGNATURE, "채널 요청 서명이 올바르지 않습니다 ($result)")
        }
    }

    private companion object {
        val log = LoggerFactory.getLogger(ChannelSignatureVerifier::class.java)
    }
}

/**
 * 모델 A 채널 수신 API (구현 명세 6절). 채널이 HOLD를 요청하고 만료 전에 확정해야 최종 확정이다 (PLAN 3.1).
 * - HOLD는 Phase 1 HoldService를 그대로 쓴다. 생성 키는 (channel, externalReservationId)
 * - 이미 있는 externalReservationId면 상태와 관계없이 새 예약을 만들지 않는다 (같은 내용 200 + 현재 상태, 다른 내용 422)
 * - 확정·취소·조회는 외부 예약 번호로 찾는다. 다른 채널의 예약은 404 (채널 사이 격리)
 * - 확정 응답이 유실되면 채널은 조회하거나 같은 요청을 다시 보낸다. 확정은 상태 조건이라 두 번 적용되지 않는다
 */
@RestController
@RequestMapping("/channel-api/{channel}")
class ChannelApiController(
    private val verifier: ChannelSignatureVerifier,
    private val holds: HoldService,
    private val transitions: TransitionService,
    private val reservations: ReservationStore,
    private val json: JsonMapper,
    private val meterRegistry: MeterRegistry,
    private val properties: ChannelProperties,
) {

    /** 모델 B 채널은 HOLD·확정·취소 경로를 쓸 수 없다. 예약 이벤트 웹훅 하나로만 알린다 (ADR 0012-1). 조회는 막지 않는다. */
    private fun requireModelA(channel: String) {
        if (properties.model(channel) != ChannelModel.A) {
            throw StayGateException(ErrorCode.CHANNEL_MODEL_MISMATCH, "모델 B 채널은 예약 이벤트 웹훅을 쓰세요 channel=$channel")
        }
    }

    @PostMapping("/holds")
    fun hold(
        @PathVariable channel: String,
        @RequestBody(required = false) body: String?,
        @RequestHeader(ChannelSignature.HEADER, required = false) signature: String?,
        request: HttpServletRequest,
    ): ResponseEntity<ReservationResponse> = handle(channel, "hold") {
        verifier.verify(channel, request, body.orEmpty(), signature)
        requireModelA(channel)
        val hold = parse(body)
        val result = holds.hold(
            HoldCommand(
                clientId = "channel:$channel",
                idempotencyKey = hold.externalReservationId,
                quoteId = hold.quoteId,
                roomTypeId = hold.roomTypeId,
                checkIn = hold.checkIn?.let(::date),
                checkOut = hold.checkOut?.let(::date),
                quantity = hold.quantity,
                channel = channel,
            ),
        )
        ResponseEntity.status(result.status).body(result.body)
    }

    @PostMapping("/reservations/{externalReservationId}/confirm")
    fun confirm(
        @PathVariable channel: String,
        @PathVariable externalReservationId: String,
        @RequestBody(required = false) body: String?,
        @RequestHeader(ChannelSignature.HEADER, required = false) signature: String?,
        request: HttpServletRequest,
    ): ResponseEntity<ReservationResponse> = handle(channel, "confirm") {
        verifier.verify(channel, request, body.orEmpty(), signature)
        requireModelA(channel)
        ResponseEntity.ok(transitions.confirm(find(channel, externalReservationId).reservationId))
    }

    @PostMapping("/reservations/{externalReservationId}/cancel")
    fun cancel(
        @PathVariable channel: String,
        @PathVariable externalReservationId: String,
        @RequestBody(required = false) body: String?,
        @RequestHeader(ChannelSignature.HEADER, required = false) signature: String?,
        request: HttpServletRequest,
    ): ResponseEntity<ReservationResponse> = handle(channel, "cancel") {
        verifier.verify(channel, request, body.orEmpty(), signature)
        requireModelA(channel)
        ResponseEntity.ok(transitions.cancel(find(channel, externalReservationId).reservationId))
    }

    @GetMapping("/reservations/{externalReservationId}")
    fun get(
        @PathVariable channel: String,
        @PathVariable externalReservationId: String,
        @RequestHeader(ChannelSignature.HEADER, required = false) signature: String?,
        request: HttpServletRequest,
    ): ResponseEntity<ReservationResponse> = handle(channel, "get") {
        verifier.verify(channel, request, "", signature)
        ResponseEntity.ok(ReservationResponse.of(find(channel, externalReservationId)))
    }

    private fun handle(channel: String, operation: String, block: () -> ResponseEntity<ReservationResponse>): ResponseEntity<ReservationResponse> =
        try {
            block().also { count(channel, operation, it.statusCode.value().toString()) }
        } catch (e: StayGateException) {
            count(channel, operation, e.code.name.lowercase())
            throw e
        }

    private fun count(channel: String, operation: String, outcome: String) =
        meterRegistry.counter("staygate.channel.requests", "channel", verifier.metricTag(channel), "operation", operation, "outcome", outcome).increment()

    private fun parse(body: String?): ChannelHoldRequest {
        val request = try {
            json.readValue(body.orEmpty(), ChannelHoldRequest::class.java)
        } catch (e: Exception) {
            throw StayGateException(ErrorCode.INVALID_REQUEST, "요청 본문을 읽을 수 없습니다")
        }
        if (request.externalReservationId.isBlank() || request.quoteId.isBlank()) {
            throw StayGateException(ErrorCode.INVALID_REQUEST, "externalReservationId·quoteId가 필요합니다")
        }
        return request
    }

    private fun date(value: String): LocalDate = try {
        LocalDate.parse(value)
    } catch (e: Exception) {
        throw StayGateException(ErrorCode.INVALID_REQUEST, "날짜 형식이 올바르지 않습니다: $value")
    }

    private fun find(channel: String, externalReservationId: String): Reservation =
        reservations.findByExternalId(channel, externalReservationId)
            ?: throw StayGateException(ErrorCode.RESERVATION_NOT_FOUND, "예약이 없습니다 channel=$channel externalReservationId=$externalReservationId")
}
