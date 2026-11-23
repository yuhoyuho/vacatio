package com.yuhoyuho.staygate.core.credential

import com.yuhoyuho.staygate.contracts.channel.ExternalStatus
import com.yuhoyuho.staygate.contracts.doorlock.CredentialState
import com.yuhoyuho.staygate.core.common.error.ErrorCode
import com.yuhoyuho.staygate.core.common.error.StayGateException
import com.yuhoyuho.staygate.core.common.time.PROPERTY_ZONE
import com.yuhoyuho.staygate.core.inventory.LedgerTransition
import com.yuhoyuho.staygate.core.outbox.AggregateType
import com.yuhoyuho.staygate.core.reservation.HoldCommand
import com.yuhoyuho.staygate.core.reservation.HoldService
import com.yuhoyuho.staygate.core.reservation.Reservation
import com.yuhoyuho.staygate.core.reservation.ReservationStatus
import com.yuhoyuho.staygate.core.reservation.TransitionService
import com.yuhoyuho.staygate.core.room.RoomAssignmentWorker
import com.yuhoyuho.staygate.core.room.RoomNight
import com.yuhoyuho.staygate.core.support.AdminApi
import com.yuhoyuho.staygate.core.support.Fixtures
import com.yuhoyuho.staygate.core.support.IntegrationTest
import com.yuhoyuho.staygate.core.support.IntegrationTestBase
import com.yuhoyuho.staygate.core.support.ModelBChannels
import com.yuhoyuho.staygate.core.support.ModelBEvents
import com.yuhoyuho.staygate.core.support.ModelBWebhook
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.test.web.servlet.MockMvc
import tools.jackson.databind.json.JsonMapper
import java.time.Duration
import java.time.Instant
import java.time.LocalDate

/**
 * 출입 권한 생명주기 (PLAN 5.5, ADR 0013-4·5·6·12·13, 구현 명세 5.1).
 * 배정 = v1 ACTIVE(유효기간 체크인 15:00 ~ 체크아웃 11:00), ASSIGNED 취소·체크아웃 = v2 REVOKED. 체크인은 권한을 바꾸지 않는다.
 * 기본 시계는 2026-12-01 12:00 KST다.
 */
@IntegrationTest
@ModelBChannels
@AutoConfigureMockMvc
class CredentialLifecycleTest(
    @Autowired private val mockMvc: MockMvc,
    @Autowired json: JsonMapper,
    @Autowired private val holds: HoldService,
    @Autowired private val transitions: TransitionService,
    @Autowired private val worker: RoomAssignmentWorker,
    @Autowired private val fx: Fixtures,
) : IntegrationTestBase() {

    private val webhook by lazy { ModelBWebhook(mockMvc, json, clock) }
    private val admin by lazy { AdminApi(mockMvc) }
    private val dec1 = LocalDate.of(2026, 12, 1)

    private fun kst(date: LocalDate, hour: Int, minute: Int): Instant = date.atTime(hour, minute).atZone(PROPERTY_ZONE).toInstant()

    private fun confirmed(checkIn: LocalDate = dec1, nights: Long = 2, key: String = "k1"): String =
        holds.hold(HoldCommand("c1", key, fx.quote("rt-1", checkIn, checkIn.plusDays(nights)).quoteId)).body.reservationId
            .also { transitions.confirm(it) }

    private fun assigned(): String {
        fx.room("rt-1", dec1, days = 3, total = 2)
        fx.rooms("rt-1", count = 2)
        return confirmed().also { worker.runOnce() }
    }

    private fun reservation(id: String) = mongoTemplate.findById(id, Reservation::class.java)!!

    private fun credentials(id: String) = mongoTemplate.findAll(Credential::class.java).filter { it.reservationId == id }

    private fun credentialEvents() = fx.outbox().filter { it.aggregateType == AggregateType.CREDENTIAL }

    @Test
    fun `배정하면 권한 v1 ACTIVE를 체크인 15시부터 체크아웃 11시까지 유효하게 발급한다`() {
        val id = assigned()

        assertThat(credentials(id)).singleElement().satisfies({
            assertThat(it.credentialId).isEqualTo("$id:rt-1-01")
            assertThat(it.roomId).isEqualTo("rt-1-01")
            assertThat(it.deviceId).isEqualTo("dl-rt-1-01")
            assertThat(it.desiredState).isEqualTo(CredentialState.ACTIVE)
            assertThat(it.version).isEqualTo(1)
            assertThat(it.validFrom).isEqualTo(Instant.parse("2026-12-01T06:00:00Z")) // 12/1 15:00 KST
            assertThat(it.validUntil).isEqualTo(Instant.parse("2026-12-03T02:00:00Z")) // 12/3 11:00 KST
            assertThat(it.issuedAt).isEqualTo(clock.instant())
            assertThat(it.revokeRequestedAt).isNull()
        })
        assertThat(credentialEvents()).singleElement().satisfies({
            assertThat(it.aggregateKey).isEqualTo("$id:rt-1-01")
            assertThat(it.aggregateVersion).isEqualTo(1)
        })
    }

    @Test
    fun `배정된 예약을 취소하면 객실 점유를 풀고 재고를 한 번 돌려주고 권한을 v2로 회수한다`() {
        val id = assigned()
        clock.advance(Duration.ofMinutes(5))

        assertThat(transitions.cancel(id).status).isEqualTo(ReservationStatus.CANCELLED)

        assertThat(mongoTemplate.findAll(RoomNight::class.java)).isEmpty()
        assertThat(fx.day("rt-1", dec1).confirmed).isZero()
        assertThat(fx.day("rt-1", dec1.plusDays(1)).confirmed).isZero()
        assertThat(fx.ledger("rt-1").filter { it.reservationId == id && it.transition == LedgerTransition.CANCEL }).hasSize(2)
        assertThat(credentials(id)).singleElement().satisfies({
            assertThat(it.desiredState).isEqualTo(CredentialState.REVOKED)
            assertThat(it.version).isEqualTo(2)
            assertThat(it.revokeRequestedAt).isEqualTo(clock.instant())
        })
        assertThat(credentialEvents().map { it.aggregateVersion }).containsExactly(1L, 2L)
        // 같은 취소를 다시 해도 그대로 (재고 반환·회수 1회)
        assertThat(transitions.cancel(id).status).isEqualTo(ReservationStatus.CANCELLED)
        assertThat(credentials(id).single().version).isEqualTo(2)
    }

    @Test
    fun `배정 전에 취소하면 권한도 도어락 전송도 없다`() {
        fx.room("rt-1", dec1, days = 3, total = 2)
        val id = confirmed(checkIn = dec1.plusDays(1), nights = 1)

        transitions.cancel(id)

        assertThat(credentials(id)).isEmpty()
        assertThat(credentialEvents()).isEmpty()
    }

    @Test
    fun `체크인은 권한을 바꾸지 않고 체크아웃이 권한을 회수하며 객실 점유와 재고는 그대로 둔다`() {
        val id = assigned()

        admin.post("/admin/reservations/$id/check-in").andExpect {
            status { isOk() }
            jsonPath("$.status") { value("CHECKED_IN") }
            jsonPath("$.roomId") { value("rt-1-01") }
        }
        assertThat(credentials(id).single().version).isEqualTo(1)
        assertThat(reservation(id).checkedInAt).isEqualTo(clock.instant())

        admin.post("/admin/reservations/$id/check-out").andExpect {
            status { isOk() }
            jsonPath("$.status") { value("CHECKED_OUT") }
        }
        assertThat(credentials(id)).singleElement().satisfies({
            assertThat(it.desiredState).isEqualTo(CredentialState.REVOKED)
            assertThat(it.version).isEqualTo(2)
        })
        assertThat(mongoTemplate.findAll(RoomNight::class.java)).hasSize(2) // 체크아웃 뒤에도 남긴다 (D-13)
        assertThat(fx.day("rt-1", dec1).confirmed).isEqualTo(1)
        // 다시 눌러도 같은 결과
        admin.post("/admin/reservations/$id/check-out").andExpect { status { isOk() } }
        assertThat(credentials(id).single().version).isEqualTo(2)
    }

    @Test
    fun `숙박 중 예약은 취소할 수 없고 배정 전 예약은 체크인할 수 없다`() {
        val id = assigned()
        val waiting = confirmed(checkIn = dec1.plusDays(1), nights = 1, key = "k2")
        transitions.checkIn(id)

        assertThatThrownBy { transitions.cancel(id) }
            .isInstanceOf(StayGateException::class.java).extracting("code").isEqualTo(ErrorCode.INVALID_TRANSITION)
        admin.post("/admin/reservations/$waiting/check-in").andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("INVALID_TRANSITION") }
        }
        AdminApi(mockMvc, token = null).post("/admin/reservations/$id/check-out").andExpect { status { isUnauthorized() } }
        assertThat(credentials(id).single().desiredState).isEqualTo(CredentialState.ACTIVE)
    }

    @Test
    fun `모델 B 배정 예약을 채널이 외부 취소하면 객실 점유를 풀고 권한을 회수한다`() {
        val checkIn = ModelBEvents.CHECK_IN
        fx.room("rt-1", checkIn, days = 2, total = 2)
        fx.rooms("rt-1", count = 2)
        webhook.send(ModelBEvents.event()).andExpect { status { isOk() } }
        clock.setTo(kst(checkIn, 0, 5))
        assertThat(worker.runOnce()).isEqualTo(1)
        val id = fx.reservations().single().reservationId
        assertThat(reservation(id).status).isEqualTo(ReservationStatus.ASSIGNED)

        webhook.send(ModelBEvents.event(version = 2, status = ExternalStatus.CANCELLED)).andExpect {
            status { isOk() }
            jsonPath("$.status") { value("CANCELLED") }
        }

        assertThat(mongoTemplate.findAll(RoomNight::class.java)).isEmpty()
        assertThat(fx.day("rt-1", checkIn).confirmed).isZero()
        assertThat(credentials(id)).singleElement().satisfies({
            assertThat(it.desiredState).isEqualTo(CredentialState.REVOKED)
            assertThat(it.version).isEqualTo(2)
        })
    }
}
