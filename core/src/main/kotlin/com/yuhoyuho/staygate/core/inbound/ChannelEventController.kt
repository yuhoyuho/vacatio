package com.yuhoyuho.staygate.core.inbound

import com.yuhoyuho.staygate.contracts.ChannelSignature
import com.yuhoyuho.staygate.contracts.channel.ChannelModel
import com.yuhoyuho.staygate.contracts.channel.ChannelReservationEvent
import com.yuhoyuho.staygate.contracts.channel.InboundEventResponse
import com.yuhoyuho.staygate.core.channel.ChannelProperties
import com.yuhoyuho.staygate.core.channel.ChannelSignatureVerifier
import com.yuhoyuho.staygate.core.common.error.ErrorCode
import com.yuhoyuho.staygate.core.common.error.StayGateException
import io.micrometer.core.instrument.MeterRegistry
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import tools.jackson.databind.json.JsonMapper

/**
 * 모델 B 예약 이벤트 웹훅 `POST /channel-api/{ch}/reservation-events` (ADR 0012-2). HTTP 변환만 하고 처리는 [ModelBService]가 한다.
 * 순서: 서명 검증(401·404) → 채널 모델 확인(모델 A 채널이면 409) → 본문 검증(400·422) → 처리(항상 200, 재고 부족 포함).
 */
@RestController
@RequestMapping("/channel-api/{channel}")
class ChannelEventController(
    private val verifier: ChannelSignatureVerifier,
    private val properties: ChannelProperties,
    private val service: ModelBService,
    private val json: JsonMapper,
    private val meterRegistry: MeterRegistry,
) {

    @PostMapping("/reservation-events")
    fun receive(
        @PathVariable channel: String,
        @RequestBody(required = false) body: String?,
        @RequestHeader(ChannelSignature.HEADER, required = false) signature: String?,
        request: HttpServletRequest,
    ): ResponseEntity<InboundEventResponse> = try {
        verifier.verify(channel, request, body.orEmpty(), signature)
        if (properties.model(channel) != ChannelModel.B) {
            throw StayGateException(ErrorCode.CHANNEL_MODEL_MISMATCH, "모델 A 채널은 예약 이벤트를 보낼 수 없습니다. HOLD → confirm을 쓰세요 channel=$channel")
        }
        ResponseEntity.ok(service.receive(ModelBEvent.from(channel, parse(body)))).also { count(channel, "200") }
    } catch (e: StayGateException) {
        count(channel, e.code.name.lowercase())
        throw e
    }

    private fun parse(body: String?): ChannelReservationEvent = try {
        json.readValue(body.orEmpty(), ChannelReservationEvent::class.java)
    } catch (e: Exception) {
        throw StayGateException(ErrorCode.INVALID_REQUEST, "요청 본문을 읽을 수 없습니다")
    }

    private fun count(channel: String, outcome: String) =
        meterRegistry.counter("staygate.channel.requests", "channel", verifier.metricTag(channel), "operation", "reservation_event", "outcome", outcome).increment()
}
