package com.yuhoyuho.staygate.core.inbound

import com.yuhoyuho.staygate.contracts.channel.ExternalStatus
import com.yuhoyuho.staygate.core.support.ApiClient
import com.yuhoyuho.staygate.core.support.ApiResponse
import com.yuhoyuho.staygate.core.support.Concurrency
import com.yuhoyuho.staygate.core.support.ConcurrencyTest
import com.yuhoyuho.staygate.core.support.Fixtures
import com.yuhoyuho.staygate.core.support.IntegrationTestBase
import com.yuhoyuho.staygate.core.support.ModelBChannels
import com.yuhoyuho.staygate.core.support.ModelBEvents.CHECK_IN
import com.yuhoyuho.staygate.core.support.ModelBEvents.event
import com.yuhoyuho.staygate.core.support.Stress
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.TestFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.server.LocalServerPort
import tools.jackson.databind.json.JsonMapper
import kotlin.random.Random

/** 모델 B 웹훅 동시 수신 (실제 HTTP). 같은 eventId는 한 번만 처리되고, 버전이 섞여 와도 외부 상태는 최대 버전이 된다. */
@ConcurrencyTest
@ModelBChannels
class InboundConcurrencyTest(
    @LocalServerPort private val port: Int,
    @Autowired private val fx: Fixtures,
    @Autowired private val json: JsonMapper,
) : IntegrationTestBase() {

    private val api by lazy { ApiClient(port) }

    private fun distribution(label: String, responses: List<ApiResponse>) =
        println("$label 응답 분포: ${responses.groupingBy { "${it.status} ${it.body.get("result")?.asString() ?: it.code}" }.eachCount().toSortedMap()}")

    /** 503(쓰기 충돌 재시도 소진)이면 채널처럼 같은 요청을 다시 보낸다. */
    private fun withRetry(random: Random, call: () -> ApiResponse): ApiResponse {
        var response = call()
        var attempt = 1
        while (response.status == 503 && attempt < 30) {
            Thread.sleep(random.nextLong(5, 50))
            response = call()
            attempt++
        }
        return response
    }

    @TestFactory
    fun `같은 eventId가 동시에 50번 와도 한 번만 처리하고 나머지는 DUPLICATE다`() =
        Stress.repeated("같은 eventId 50건", reset = ::데이터와_시계_초기화) {
            fx.room("rt-1", CHECK_IN, days = 2, total = 3)
            val body = json.writeValueAsString(event(version = 2, status = ExternalStatus.CANCELLED))
            val random = Random(1124)

            val responses = Concurrency.run(tasks = 50, threads = 50) {
                withRetry(random) { api.reservationEvent("airbnb", body, clock.instant().epochSecond) }
            }

            distribution("같은 eventId", responses)
            assertThat(responses.map { it.status }).containsOnly(200)
            assertThat(responses.count { it.text("result") == "APPLIED" }).isEqualTo(1)
            assertThat(responses.count { it.text("result") == "DUPLICATE" }).isEqualTo(49)
            assertThat(mongoTemplate.findAll(InboundEvent::class.java)).hasSize(1)
            assertThat(mongoTemplate.findAll(ExternalReservationState::class.java)).singleElement().extracting("lastExternalVersion").isEqualTo(2L)
        }

    @TestFactory
    fun `한 예약의 버전 1~20 이벤트가 섞여 동시에 와도 외부 상태는 버전 20이다`() =
        Stress.repeated("버전 섞임 20건", reset = ::데이터와_시계_초기화) { round ->
            fx.room("rt-1", CHECK_IN, days = 2, total = 3)
            val random = Random(2026L + round)
            val versions = (1L..20L).shuffled(random)

            val responses = Concurrency.run(tasks = versions.size, threads = versions.size) { i ->
                val body = json.writeValueAsString(event(version = versions[i], status = ExternalStatus.CANCELLED))
                withRetry(random) { api.reservationEvent("airbnb", body, clock.instant().epochSecond) }
            }

            distribution("버전 섞임", responses)
            assertThat(responses.map { it.status }).containsOnly(200)
            assertThat(responses.map { it.text("result") }.toSet()).isSubsetOf("APPLIED", "STALE")
            val state = mongoTemplate.findAll(ExternalReservationState::class.java).single()
            assertThat(state.lastExternalVersion).isEqualTo(20)
            assertThat(state.lastExternalStatus).isEqualTo(ExternalStatus.CANCELLED)
            assertThat(mongoTemplate.findAll(InboundEvent::class.java)).hasSize(20)
            assertThat(fx.reservations()).isEmpty()
        }
}
