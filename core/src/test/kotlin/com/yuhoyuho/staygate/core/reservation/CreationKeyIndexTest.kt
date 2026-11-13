package com.yuhoyuho.staygate.core.reservation

import com.yuhoyuho.staygate.core.support.Fixtures
import com.yuhoyuho.staygate.core.support.IntegrationTest
import com.yuhoyuho.staygate.core.support.IntegrationTestBase
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.dao.DuplicateKeyException
import java.time.LocalDate
import java.util.UUID

/**
 * PLAN 5.3 필수 테스트: "서로 다른 API 예약 여러 건과 채널 예약 여러 건을 섞어 생성 → 생성 키 인덱스 충돌 0".
 * 실제 `reservations` 컬렉션과 앱이 만든 인덱스(api_creation_key, channel_external_id)로 확인한다.
 * 일반 unique 복합 인덱스였다면 필드가 없는 문서끼리 null로 충돌했을 것이다 → 출처별 partial unique 인덱스.
 *
 * Phase 1 구현 명세 7.6에 있었지만 작성하지 않아 Phase 2 첫 작업(U0)으로 넘어왔다. 채널 예약은 직접 삽입한다.
 */
@IntegrationTest
class CreationKeyIndexTest(
    @Autowired private val holds: HoldService,
    @Autowired private val fx: Fixtures,
) : IntegrationTestBase() {

    private val checkIn = LocalDate.of(2026, 12, 24)

    private fun channelReservation(channel: String, externalReservationId: String) = Reservation(
        reservationId = UUID.randomUUID().toString(),
        source = ReservationSource.CHANNEL,
        channel = channel,
        externalReservationId = externalReservationId,
        roomTypeId = "rt-1",
        checkIn = "2026-12-24",
        checkOut = "2026-12-25",
        nights = listOf("2026-12-24"),
        quantity = 1,
        priceSnapshot = PriceSnapshot(emptyList(), 0, emptyList()),
        status = ReservationStatus.CONFIRMED,
        version = 1,
        createdAt = clock.instant(),
        updatedAt = clock.instant(),
    )

    private fun apiReservation(clientId: String, creationKey: String) = channelReservation("unused", "unused").copy(
        source = ReservationSource.API,
        channel = null,
        externalReservationId = null,
        clientId = clientId,
        creationKey = creationKey,
    )

    @Test
    fun `API 예약과 채널 예약을 섞어 만들어도 생성 키 인덱스가 서로 충돌하지 않는다`() {
        fx.room("rt-1", checkIn, days = 1, total = 10)
        val quote = fx.quote("rt-1", checkIn, checkIn.plusDays(1))
        // API 예약: 실제 HOLD 경로 (clientId·creationKey 있음, channel·externalReservationId 없음)
        repeat(3) { holds.hold(HoldCommand("c1", "k-$it", quote.quoteId)) }
        holds.hold(HoldCommand("c2", "k-0", quote.quoteId)) // 다른 클라이언트의 같은 키
        // 채널 예약: clientId·creationKey 없음 (null). 다른 채널의 같은 외부 예약 번호도 허용
        listOf("naver" to "e-1", "naver" to "e-2", "agoda" to "e-1", "agoda" to "e-2").forEach { (channel, id) ->
            mongoTemplate.insert(channelReservation(channel, id))
        }

        val reservations = fx.reservations()
        assertThat(reservations).hasSize(8)
        assertThat(reservations.groupingBy { it.source }.eachCount())
            .containsExactlyInAnyOrderEntriesOf(mapOf(ReservationSource.API to 4, ReservationSource.CHANNEL to 4))
    }

    @Test
    fun `같은 채널의 같은 외부 예약 번호는 두 번 저장되지 않는다`() {
        mongoTemplate.insert(channelReservation("naver", "e-1"))

        assertThatThrownBy { mongoTemplate.insert(channelReservation("naver", "e-1")) }
            .isInstanceOf(DuplicateKeyException::class.java)
            .hasMessageContaining("channel_external_id")
        assertThat(fx.reservations()).hasSize(1)
    }

    @Test
    fun `같은 클라이언트의 같은 생성 키는 두 번 저장되지 않는다`() {
        mongoTemplate.insert(apiReservation("c1", "k-1"))

        assertThatThrownBy { mongoTemplate.insert(apiReservation("c1", "k-1")) }
            .isInstanceOf(DuplicateKeyException::class.java)
            .hasMessageContaining("api_creation_key")
        assertThat(fx.reservations()).hasSize(1)
    }
}
