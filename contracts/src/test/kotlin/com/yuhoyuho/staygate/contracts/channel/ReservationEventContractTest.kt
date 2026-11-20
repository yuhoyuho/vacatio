package com.yuhoyuho.staygate.contracts.channel

import com.yuhoyuho.staygate.contracts.ChannelSignature
import com.yuhoyuho.staygate.contracts.ChannelSignature.Verification
import org.assertj.core.api.Assertions.assertThat
import tools.jackson.module.kotlin.jacksonObjectMapper
import tools.jackson.module.kotlin.readValue
import kotlin.test.Test

/** 모델 B 예약 이벤트 계약 (ADR 0012-2). core와 시뮬레이터가 같은 JSON을 주고받는다. */
class ReservationEventContractTest {

    private val mapper = jacksonObjectMapper()

    private val event = ChannelReservationEvent(
        eventId = "airbnb-evt-1",
        externalReservationId = "airbnb-r-1",
        externalVersion = 2,
        externalStatus = ExternalStatus.CANCELLED,
        roomTypeId = "rt-1",
        checkIn = "2027-01-04",
        checkOut = "2027-01-06",
        quantity = 1,
        reportedTotal = 200_000,
        occurredAt = "2026-11-20T01:02:03Z",
    )

    @Test
    fun `예약 이벤트는 JSON으로 보냈다가 읽어도 같은 값이다`() {
        val json = mapper.writeValueAsString(event)

        assertThat(mapper.readValue<ChannelReservationEvent>(json)).isEqualTo(event)
        assertThat(mapper.readTree(json).get("externalStatus").asString()).isEqualTo("CANCELLED")
    }

    @Test
    fun `수신 응답은 예약이 없는 결과도 왕복한다`() {
        val stale = InboundEventResponse(InboundResult.STALE)
        val applied = InboundEventResponse(InboundResult.APPLIED, reservationId = "res-1", status = "PENDING_REVIEW")

        assertThat(mapper.readValue<InboundEventResponse>(mapper.writeValueAsString(stale))).isEqualTo(stale)
        assertThat(mapper.readValue<InboundEventResponse>(mapper.writeValueAsString(applied))).isEqualTo(applied)
    }

    @Test
    fun `이벤트 본문의 외부 버전이나 상태를 바꾸면 서명이 맞지 않는다`() {
        val path = ChannelApiPaths.reservationEvents("airbnb")
        val body = mapper.writeValueAsString(event)
        val header = ChannelSignature.sign("dev-only-airbnb-secret", "POST", path, body, 1_800_000_000L)
        fun verify(b: String) = ChannelSignature.verify("dev-only-airbnb-secret", header, "POST", path, b, 1_800_000_000L)

        assertThat(verify(body)).isEqualTo(Verification.VALID)
        assertThat(verify(mapper.writeValueAsString(event.copy(externalVersion = 3)))).isEqualTo(Verification.MISMATCH)
        assertThat(verify(mapper.writeValueAsString(event.copy(externalStatus = ExternalStatus.CONFIRMED)))).isEqualTo(Verification.MISMATCH)
    }

    @Test
    fun `채널 API 경로는 채널 이름을 포함한다`() {
        assertThat(ChannelApiPaths.reservationEvents("booking")).isEqualTo("/channel-api/booking/reservation-events")
        assertThat(ChannelApiPaths.holds("naver")).isEqualTo("/channel-api/naver/holds")
    }

    @Test
    fun `채널 모델은 A와 B 두 가지다`() {
        assertThat(ChannelModel.entries).containsExactly(ChannelModel.A, ChannelModel.B)
    }
}
