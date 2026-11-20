package com.yuhoyuho.staygate.core.inbound

import com.yuhoyuho.staygate.contracts.channel.ExternalStatus
import com.yuhoyuho.staygate.contracts.channel.InboundResult
import com.yuhoyuho.staygate.core.support.Fixtures
import com.yuhoyuho.staygate.core.support.IntegrationTest
import com.yuhoyuho.staygate.core.support.IntegrationTestBase
import com.yuhoyuho.staygate.core.support.ModelBChannels
import com.yuhoyuho.staygate.core.support.ModelBEvents.CHECK_IN
import com.yuhoyuho.staygate.core.support.ModelBEvents.event
import com.yuhoyuho.staygate.core.support.ModelBWebhook
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.test.web.servlet.MockMvc
import tools.jackson.databind.json.JsonMapper

/** 모델 B 웹훅 수신 경계 (ADR 0012-1·2): 같은 eventId 재수신, 내용이 다른 재사용, 채널 모델 불일치, 서명, 요청 검증. */
@IntegrationTest
@ModelBChannels
@AutoConfigureMockMvc
class InboundIdempotencyTest(
    @Autowired mockMvc: MockMvc,
    @Autowired json: JsonMapper,
    @Autowired private val fx: Fixtures,
) : IntegrationTestBase() {

    private val webhook by lazy { ModelBWebhook(mockMvc, json, clock) }

    @BeforeEach
    fun 재고() = fx.room("rt-1", CHECK_IN, days = 2, total = 3)

    private fun inboundEvents() = mongoTemplate.findAll(InboundEvent::class.java)

    @Test
    fun `같은 eventId를 다시 받으면 처리하지 않고 처음 결과를 DUPLICATE로 돌려준다`() {
        val cancelled = event(version = 2, status = ExternalStatus.CANCELLED)
        webhook.send(cancelled).andExpect { jsonPath("$.result") { value("APPLIED") } }

        webhook.send(cancelled).andExpect {
            status { isOk() }
            jsonPath("$.result") { value("DUPLICATE") }
        }

        assertThat(inboundEvents()).singleElement().satisfies({
            assertThat(it.result).isEqualTo(InboundResult.APPLIED)
            assertThat(it.channel).isEqualTo("airbnb")
            assertThat(it.eventId).isEqualTo(cancelled.eventId)
        })
        assertThat(mongoTemplate.findAll(ExternalReservationState::class.java)).singleElement().extracting("lastExternalVersion").isEqualTo(2L)
    }

    @Test
    fun `같은 eventId에 다른 내용이 오면 422이고 아무것도 바꾸지 않는다`() {
        val first = event(version = 2, status = ExternalStatus.CANCELLED)
        webhook.send(first)

        webhook.send(first.copy(externalVersion = 9)).andExpect {
            status { isUnprocessableContent() }
            jsonPath("$.code") { value("IDEMPOTENCY_KEY_REUSED") }
        }

        assertThat(inboundEvents()).hasSize(1)
        assertThat(mongoTemplate.findAll(ExternalReservationState::class.java)).singleElement().extracting("lastExternalVersion").isEqualTo(2L)
    }

    @Test
    fun `모델 A 채널이 예약 이벤트를 보내면 409 CHANNEL_MODEL_MISMATCH이고 기록하지 않는다`() {
        webhook.send(event(ext = "naver-r-1", status = ExternalStatus.CANCELLED), channel = "naver").andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("CHANNEL_MODEL_MISMATCH") }
        }

        assertThat(inboundEvents()).isEmpty()
        assertThat(mongoTemplate.findAll(ExternalReservationState::class.java)).isEmpty()
    }

    @Test
    fun `서명이 맞지 않으면 401이고 기록하지 않는다`() {
        webhook.send(event(status = ExternalStatus.CANCELLED), secret = "dev-only-booking-secret").andExpect {
            status { isUnauthorized() }
            jsonPath("$.code") { value("INVALID_SIGNATURE") }
        }

        assertThat(inboundEvents()).isEmpty()
    }

    @Test
    fun `형식이 틀린 이벤트는 400 또는 422로 거절하고 기록하지 않는다`() {
        webhook.send(event(), body = """{"eventId":"x"}""").andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value("INVALID_REQUEST") }
        }
        webhook.send(event(checkOut = CHECK_IN)).andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value("INVALID_REQUEST") }
        }
        webhook.send(event(version = 0)).andExpect { status { isBadRequest() } }
        webhook.send(event(quantity = 2)).andExpect {
            status { isUnprocessableContent() }
            jsonPath("$.code") { value("QUANTITY_NOT_SUPPORTED") }
        }

        assertThat(inboundEvents()).isEmpty()
    }
}
