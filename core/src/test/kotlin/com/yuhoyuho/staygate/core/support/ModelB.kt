package com.yuhoyuho.staygate.core.support

import com.yuhoyuho.staygate.contracts.ChannelSignature
import com.yuhoyuho.staygate.contracts.channel.ChannelApiPaths
import com.yuhoyuho.staygate.contracts.channel.ChannelReservationEvent
import com.yuhoyuho.staygate.contracts.channel.ExternalStatus
import org.springframework.http.HttpMethod
import org.springframework.http.MediaType
import org.springframework.test.context.TestPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.request
import tools.jackson.databind.json.JsonMapper
import java.time.Clock
import java.time.LocalDate

/** 모델 B 테스트의 채널 설정: airbnb·booking이 모델 B, 나머지는 A (ADR 0012-1, 실험과 같은 배치). 같은 설정끼리 컨텍스트를 공유한다. */
@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.RUNTIME)
@TestPropertySource(properties = ["staygate.channels.model-b=airbnb,booking"])
annotation class ModelBChannels

/** 모델 B 예약 이벤트 만들기. eventId 기본값은 (외부 예약, 버전, 상태)마다 하나다. */
object ModelBEvents {
    val CHECK_IN: LocalDate = LocalDate.of(2026, 12, 24)

    fun event(
        ext: String = "airbnb-r-1",
        version: Long = 1,
        status: ExternalStatus = ExternalStatus.CONFIRMED,
        roomTypeId: String = "rt-1",
        checkIn: LocalDate = CHECK_IN,
        checkOut: LocalDate = CHECK_IN.plusDays(2),
        quantity: Int = 1,
        // 기본값은 Fixtures 1박 요금(100,000) × 박 수 = 중앙 가격과 같은 금액 (가격 불일치 없음)
        reportedTotal: Long = 100_000L * java.time.temporal.ChronoUnit.DAYS.between(checkIn, checkOut),
        eventId: String = "$ext-v$version-$status",
        occurredAt: String = "2026-12-01T02:59:00Z",
    ) = ChannelReservationEvent(eventId, ext, version, status, roomTypeId, checkIn.toString(), checkOut.toString(), quantity, reportedTotal, occurredAt)
}

/** MockMvc로 서명된 예약 이벤트 웹훅을 보낸다. */
class ModelBWebhook(private val mockMvc: MockMvc, private val json: JsonMapper, private val clock: Clock) {

    fun send(
        event: ChannelReservationEvent,
        channel: String = "airbnb",
        body: String = json.writeValueAsString(event),
        secret: String = "dev-only-$channel-secret",
        signature: String? = ChannelSignature.sign(secret, "POST", ChannelApiPaths.reservationEvents(channel), body, clock.instant().epochSecond),
    ): ResultActionsDsl = mockMvc.request(HttpMethod.POST, ChannelApiPaths.reservationEvents(channel)) {
        contentType = MediaType.APPLICATION_JSON
        content = body
        signature?.let { header(ChannelSignature.HEADER, it) }
    }
}

/** 운영자 API 호출 (ADR 0012-10). 테스트 기본 토큰은 application.yml의 개발용 기본값이다. */
class AdminApi(private val mockMvc: MockMvc, private val token: String? = DEV_TOKEN) {

    fun get(path: String): ResultActionsDsl = mockMvc.request(HttpMethod.GET, path) { token?.let { header(HEADER, it) } }

    fun post(path: String, body: String = ""): ResultActionsDsl = mockMvc.request(HttpMethod.POST, path) {
        contentType = MediaType.APPLICATION_JSON
        content = body
        token?.let { header(HEADER, it) }
    }

    companion object {
        const val HEADER = "X-Admin-Token"
        const val DEV_TOKEN = "dev-only-admin-token"
    }
}
