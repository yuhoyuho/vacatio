package com.yuhoyuho.staygate.core.channel

import com.yuhoyuho.staygate.contracts.ChannelSignature
import com.yuhoyuho.staygate.core.support.Concurrency
import com.yuhoyuho.staygate.core.support.ConcurrencyTest
import com.yuhoyuho.staygate.core.support.Fixtures
import com.yuhoyuho.staygate.core.support.IntegrationTestBase
import com.yuhoyuho.staygate.core.support.Stress
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.TestFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.server.LocalServerPort
import tools.jackson.databind.json.JsonMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.LocalDate

/**
 * 채널이 같은 HOLD를 동시에 여러 번 보낸다 (중복 웹훅 15% 장애의 극단): 예약 1건, 모두 같은 reservationId (PLAN 5.3).
 * 실제 HTTP + 서명으로 보낸다. 쓰기 충돌에서 진 쪽은 커밋된 멱등 기록을 대기 조회해 같은 응답을 받는다 (ADR 0007-4).
 */
@ConcurrencyTest
class ChannelHoldIdempotencyTest(@LocalServerPort private val port: Int, @Autowired private val fx: Fixtures) : IntegrationTestBase() {

    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()
    private val json = JsonMapper.builder().build()
    private val checkIn = LocalDate.of(2026, 12, 24)

    @TestFactory
    fun `같은 외부 예약 번호의 HOLD 50건이 동시에 와도 예약은 하나이고 모두 같은 예약을 받는다`() =
        Stress.repeated("채널 같은 키 50건", reset = ::데이터와_시계_초기화) {
            fx.room("rt-1", checkIn, days = 2, total = 10)
            val quoteId = fx.quote("rt-1", checkIn, checkIn.plusDays(2)).quoteId
            val path = "/channel-api/naver/holds"
            val body = """{"externalReservationId":"naver-dup","quoteId":"$quoteId"}"""

            val responses = Concurrency.run(tasks = 50, threads = 50) {
                val request = HttpRequest.newBuilder(URI.create("http://localhost:$port$path"))
                    .timeout(Duration.ofSeconds(30))
                    .header("Content-Type", "application/json")
                    .header(ChannelSignature.HEADER, ChannelSignature.sign("dev-only-naver-secret", "POST", path, body, clock.instant().epochSecond))
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build()
                http.send(request, HttpResponse.BodyHandlers.ofString())
            }

            println("채널 같은 키 50건 응답 분포: " + responses.groupingBy { it.statusCode() }.eachCount())
            assertThat(responses).allSatisfy { assertThat(it.statusCode()).isIn(200, 201) }
            assertThat(responses.map { json.readTree(it.body()).get("reservationId").asString() }.toSet()).hasSize(1)
            assertThat(fx.reservations()).hasSize(1)
            assertThat(fx.day("rt-1", checkIn).held).isEqualTo(1)
        }
}
