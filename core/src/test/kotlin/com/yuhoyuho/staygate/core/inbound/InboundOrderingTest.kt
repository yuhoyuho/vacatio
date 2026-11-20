package com.yuhoyuho.staygate.core.inbound

import com.yuhoyuho.staygate.contracts.channel.ExternalStatus
import com.yuhoyuho.staygate.contracts.channel.InboundResult
import com.yuhoyuho.staygate.core.inventory.InventoryLedgerEntry
import com.yuhoyuho.staygate.core.outbox.AggregateType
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

/**
 * 모델 B 순서 역전 (PLAN 5.3, ADR 0012-2): 외부 버전이 저장된 버전 이하이면 STALE이고 아무것도 바꾸지 않는다.
 * 외부 상태는 예약이 없어도 남기므로, 취소 v2가 생성 v1보다 먼저 와도 예약이 생기지 않는다.
 */
@IntegrationTest
@ModelBChannels
@AutoConfigureMockMvc
class InboundOrderingTest(
    @Autowired mockMvc: MockMvc,
    @Autowired json: JsonMapper,
    @Autowired private val fx: Fixtures,
) : IntegrationTestBase() {

    private val webhook by lazy { ModelBWebhook(mockMvc, json, clock) }

    @BeforeEach
    fun 재고() = fx.room("rt-1", CHECK_IN, days = 2, total = 3)

    private fun externalStates() = mongoTemplate.findAll(ExternalReservationState::class.java)

    private fun assertInventoryUntouched() {
        listOf(CHECK_IN, CHECK_IN.plusDays(1)).forEach {
            assertThat(fx.day("rt-1", it)).extracting("held", "confirmed", "version").containsExactly(0, 0, 0L)
        }
        assertThat(mongoTemplate.findAll(InventoryLedgerEntry::class.java)).isEmpty()
    }

    @Test
    fun `취소 v2가 생성 v1보다 먼저 오면 예약을 만들지 않고 외부 상태만 CANCELLED v2로 남긴다`() {
        webhook.send(event(version = 2, status = ExternalStatus.CANCELLED)).andExpect {
            status { isOk() }
            jsonPath("$.result") { value("APPLIED") }
            jsonPath("$.reservationId") { doesNotExist() }
        }
        webhook.send(event(version = 1, status = ExternalStatus.CONFIRMED)).andExpect {
            status { isOk() }
            jsonPath("$.result") { value("STALE") }
            jsonPath("$.reservationId") { doesNotExist() }
        }

        assertThat(fx.reservations()).isEmpty()
        assertThat(externalStates()).singleElement().satisfies({
            assertThat(it.channel).isEqualTo("airbnb")
            assertThat(it.externalReservationId).isEqualTo("airbnb-r-1")
            assertThat(it.lastExternalVersion).isEqualTo(2)
            assertThat(it.lastExternalStatus).isEqualTo(ExternalStatus.CANCELLED)
            assertThat(it.reservationId).isNull()
        })
        assertInventoryUntouched()
        assertThat(fx.outbox().filter { it.aggregateType == AggregateType.RESERVATION }).isEmpty()
    }

    @Test
    fun `저장된 외부 버전 이하의 다른 이벤트는 STALE이고 외부 상태를 바꾸지 않는다`() {
        webhook.send(event(version = 3, status = ExternalStatus.CANCELLED)).andExpect { jsonPath("$.result") { value("APPLIED") } }

        webhook.send(event(version = 3, status = ExternalStatus.CANCELLED, eventId = "other-event-same-version")).andExpect {
            status { isOk() }
            jsonPath("$.result") { value("STALE") }
        }
        webhook.send(event(version = 2, status = ExternalStatus.CANCELLED)).andExpect { jsonPath("$.result") { value("STALE") } }

        assertThat(externalStates()).singleElement().extracting("lastExternalVersion").isEqualTo(3L)
        assertThat(mongoTemplate.findAll(InboundEvent::class.java).map { it.result })
            .containsExactlyInAnyOrder(InboundResult.APPLIED, InboundResult.STALE, InboundResult.STALE)
        assertInventoryUntouched()
    }

    @Test
    fun `같은 외부 예약 번호라도 채널이 다르면 외부 상태를 따로 둔다`() {
        webhook.send(event(ext = "shared-1", version = 5, status = ExternalStatus.CANCELLED), channel = "airbnb")
        webhook.send(event(ext = "shared-1", version = 1, status = ExternalStatus.CANCELLED), channel = "booking").andExpect {
            jsonPath("$.result") { value("APPLIED") }
        }

        assertThat(externalStates().associate { it.channel to it.lastExternalVersion }).containsExactlyInAnyOrderEntriesOf(mapOf("airbnb" to 5L, "booking" to 1L))
    }
}
