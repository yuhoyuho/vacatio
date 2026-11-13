package com.yuhoyuho.staygate.core.channel

import com.yuhoyuho.staygate.contracts.ChannelSignature
import com.yuhoyuho.staygate.core.idempotency.IdempotencyRecord
import com.yuhoyuho.staygate.core.inventory.LedgerTransition
import com.yuhoyuho.staygate.core.reservation.ReservationSource
import com.yuhoyuho.staygate.core.reservation.ReservationStatus
import com.yuhoyuho.staygate.core.support.Fixtures
import com.yuhoyuho.staygate.core.support.IntegrationTest
import com.yuhoyuho.staygate.core.support.IntegrationTestBase
import io.micrometer.core.instrument.MeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.data.mongodb.core.query.Query
import org.springframework.http.HttpMethod
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.request
import java.time.Duration
import java.time.LocalDate

/** 모델 A 채널 수신 API (구현 명세 6절, PLAN 5.3 "오래된 생성 웹훅 재도착 → 새 예약 0", PLAN 6절 "confirm 응답 유실"). */
@IntegrationTest
@AutoConfigureMockMvc
class ChannelApiTest(
    @Autowired private val mockMvc: MockMvc,
    @Autowired private val fx: Fixtures,
    @Autowired private val meterRegistry: MeterRegistry,
) : IntegrationTestBase() {

    private val checkIn = LocalDate.of(2026, 12, 24)
    private lateinit var quoteId: String

    @BeforeEach
    fun 재고와_견적() {
        fx.room("rt-1", checkIn, days = 2, total = 3)
        quoteId = fx.quote("rt-1", checkIn, checkIn.plusDays(2)).quoteId
    }

    private fun call(
        method: HttpMethod,
        path: String,
        body: String = "",
        channel: String = "naver",
        secret: String = "dev-only-$channel-secret",
        signedAt: Long = clock.instant().epochSecond,
        signature: String? = ChannelSignature.sign(secret, method.name(), path, body, signedAt),
    ): ResultActionsDsl = mockMvc.request(method, path) {
        contentType = MediaType.APPLICATION_JSON
        content = body
        signature?.let { header(ChannelSignature.HEADER, it) }
    }

    private fun holdBody(ext: String = "naver-1", quote: String = quoteId) = """{"externalReservationId":"$ext","quoteId":"$quote"}"""

    private fun hold(ext: String = "naver-1", channel: String = "naver", body: String = holdBody(ext)) =
        call(HttpMethod.POST, "/channel-api/$channel/holds", body, channel)

    private fun confirm(ext: String = "naver-1", channel: String = "naver") =
        call(HttpMethod.POST, "/channel-api/$channel/reservations/$ext/confirm", channel = channel)

    private fun cancel(ext: String = "naver-1") = call(HttpMethod.POST, "/channel-api/naver/reservations/$ext/cancel")

    @Test
    fun `서명이 맞는 채널 HOLD는 채널 예약을 만든다`() {
        hold().andExpect {
            status { isCreated() }
            jsonPath("$.status") { value("HOLD") }
            jsonPath("$.channel") { value("naver") }
            jsonPath("$.externalReservationId") { value("naver-1") }
        }

        val reservation = fx.reservations().single()
        assertThat(reservation.source).isEqualTo(ReservationSource.CHANNEL)
        assertThat(reservation.channel).isEqualTo("naver")
        assertThat(reservation.externalReservationId).isEqualTo("naver-1")
        assertThat(reservation.clientId).isNull()
        assertThat(reservation.creationKey).isNull()
        assertThat(fx.day("rt-1", checkIn).held).isEqualTo(1)
    }

    @Test
    fun `서명이 없거나 틀리거나 만료되면 401이고 아무것도 바뀌지 않는다`() {
        val path = "/channel-api/naver/holds"
        val now = clock.instant().epochSecond
        listOf(
            call(HttpMethod.POST, path, holdBody(), signature = null),
            call(HttpMethod.POST, path, holdBody(), secret = "dev-only-agoda-secret"),
            call(HttpMethod.POST, path, holdBody(), signedAt = now - 301),
            call(HttpMethod.POST, path, holdBody(), signature = ChannelSignature.sign("dev-only-naver-secret", "POST", path, holdBody("other"), now)),
        ).forEach { it.andExpect { status { isUnauthorized() }; jsonPath("$.code") { value("INVALID_SIGNATURE") } } }

        assertThat(fx.reservations()).isEmpty()
        assertThat(fx.day("rt-1", checkIn).held).isZero()
    }

    @Test
    fun `알 수 없는 채널은 404 UNKNOWN_CHANNEL이다`() {
        hold(channel = "unknown").andExpect {
            status { isNotFound() }
            jsonPath("$.code") { value("UNKNOWN_CHANNEL") }
        }
    }

    @Test
    fun `알 수 없는 채널 이름은 지표 태그로 그대로 쓰지 않는다`() {
        (1..3).forEach { hold(channel = "random-$it") }

        val tags = meterRegistry.find("staygate.channel.requests").counters().map { it.id.getTag("channel") }
        assertThat(tags).noneMatch { it!!.startsWith("random-") }.contains("unknown")
    }

    @Test
    fun `같은 외부 예약 번호를 다시 보내면 같은 예약을 돌려주고 다른 내용이면 422다`() {
        hold().andExpect { status { isCreated() } }
        hold().andExpect { status { isCreated() } } // 멱등 기록의 처음 응답 그대로

        val otherQuote = fx.quote("rt-1", checkIn, checkIn.plusDays(1)).quoteId
        hold(body = holdBody(quote = otherQuote)).andExpect {
            status { isUnprocessableContent() }
            jsonPath("$.code") { value("IDEMPOTENCY_KEY_REUSED") }
        }
        assertThat(fx.reservations()).hasSize(1)
        assertThat(fx.day("rt-1", checkIn).held).isEqualTo(1)
    }

    @Test
    fun `채널이 다르면 같은 외부 예약 번호도 다른 예약이다`() {
        hold(ext = "e-1", channel = "naver").andExpect { status { isCreated() } }
        hold(ext = "e-1", channel = "agoda").andExpect { status { isCreated() } }

        assertThat(fx.reservations().map { it.channel }).containsExactlyInAnyOrder("naver", "agoda")
    }

    @Test
    fun `취소된 예약의 오래된 생성 요청이 다시 와도 새 예약을 만들지 않는다`() {
        hold().andExpect { status { isCreated() } }
        cancel().andExpect { status { isOk() } }
        // 멱등 기록이 TTL(7일)로 사라진 뒤에 도착한 경우까지 (영구 생성 키가 막는다)
        mongoTemplate.remove(Query(), IdempotencyRecord::class.java)
        flushRedis() // 응답 캐시(수 분)도 이미 사라진 시점이다
        clock.advance(Duration.ofDays(8))

        hold().andExpect {
            status { isOk() }
            jsonPath("$.status") { value("CANCELLED") }
        }

        assertThat(fx.reservations()).singleElement().extracting { it.status }.isEqualTo(ReservationStatus.CANCELLED)
        assertThat(fx.day("rt-1", checkIn).held).isZero()
    }

    @Test
    fun `확정 응답이 유실돼 같은 확정을 다시 보내도 재고는 한 번만 옮겨진다`() {
        hold().andExpect { status { isCreated() } }
        confirm().andExpect { status { isOk() } } // 이 응답이 채널에 닿지 않았다고 가정

        call(HttpMethod.GET, "/channel-api/naver/reservations/naver-1").andExpect { jsonPath("$.status") { value("CONFIRMED") } }
        confirm().andExpect {
            status { isOk() }
            jsonPath("$.status") { value("CONFIRMED") }
        }

        assertThat(fx.day("rt-1", checkIn)).extracting("held", "confirmed").containsExactly(0, 1)
        assertThat(fx.ledger("rt-1").count { it.transition == LedgerTransition.CONFIRM }).isEqualTo(2) // 2박 × 1회
    }

    @Test
    fun `다른 채널의 예약은 확정할 수 없다`() {
        hold().andExpect { status { isCreated() } }

        confirm(channel = "agoda").andExpect {
            status { isNotFound() }
            jsonPath("$.code") { value("RESERVATION_NOT_FOUND") }
        }
        assertThat(fx.reservations().single().status).isEqualTo(ReservationStatus.HOLD)
    }

    @Test
    fun `본문이 비었거나 외부 예약 번호가 없으면 400이다`() {
        hold(body = "").andExpect { status { isBadRequest() } }
        hold(body = """{"externalReservationId":"","quoteId":"$quoteId"}""").andExpect { status { isBadRequest() } }
    }
}
