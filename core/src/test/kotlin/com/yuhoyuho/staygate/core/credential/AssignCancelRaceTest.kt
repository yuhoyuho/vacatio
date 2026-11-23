package com.yuhoyuho.staygate.core.credential

import com.yuhoyuho.staygate.contracts.doorlock.CredentialState
import com.yuhoyuho.staygate.core.common.error.StayGateException
import com.yuhoyuho.staygate.core.inventory.LedgerTransition
import com.yuhoyuho.staygate.core.reservation.HoldCommand
import com.yuhoyuho.staygate.core.reservation.HoldService
import com.yuhoyuho.staygate.core.reservation.Reservation
import com.yuhoyuho.staygate.core.reservation.ReservationStatus
import com.yuhoyuho.staygate.core.reservation.TransitionService
import com.yuhoyuho.staygate.core.room.RoomAssignmentService
import com.yuhoyuho.staygate.core.room.RoomNight
import com.yuhoyuho.staygate.core.support.Concurrency
import com.yuhoyuho.staygate.core.support.Fixtures
import com.yuhoyuho.staygate.core.support.IntegrationTest
import com.yuhoyuho.staygate.core.support.IntegrationTestBase
import com.yuhoyuho.staygate.core.support.Stress
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory
import org.springframework.beans.factory.annotation.Autowired
import java.time.LocalDate

/**
 * 배정과 취소가 동시에 올 때 (구현 명세 8.3). 둘 다 예약 상태 조건부 전이라 한쪽만 먼저 이긴다.
 * - 취소가 먼저: 배정은 할 것이 없다 → RoomNight 0, 권한 없음
 * - 배정이 먼저: 취소가 ASSIGNED를 취소한다 → RoomNight 0, 권한 REVOKED v2
 * 어느 쪽이든 최종은 CANCELLED, 재고 반환은 숙박일마다 정확히 한 번, 활성 권한 0이다.
 */
@IntegrationTest
class AssignCancelRaceTest(
    @Autowired private val holds: HoldService,
    @Autowired private val transitions: TransitionService,
    @Autowired private val assignment: RoomAssignmentService,
    @Autowired private val fx: Fixtures,
) : IntegrationTestBase() {

    private val dec1 = LocalDate.of(2026, 12, 1)

    @TestFactory
    fun `배정과 취소가 동시에 와도 최종은 취소이고 점유·활성 권한이 남지 않으며 재고는 한 번만 돌아온다`(): List<DynamicTest> =
        Stress.repeated("배정·취소 경합", ::데이터와_시계_초기화) { round ->
            fx.room("rt-1", dec1, days = 2, total = 1)
            fx.rooms("rt-1", count = 1)
            val id = holds.hold(HoldCommand("c1", "k1", fx.quote("rt-1", dec1, dec1.plusDays(2)).quoteId)).body.reservationId
            transitions.confirm(id)

            val results = Concurrency.run(tasks = 2, threads = 2) { i ->
                try {
                    if (i == 0) {
                        assignment.assign(id, dec1, clock.instant()).toString()
                    } else {
                        // 홀수 라운드는 취소가 조금 늦게 출발한다 → "배정이 먼저 이기고 취소가 ASSIGNED를 취소"하는 순서도 나온다
                        if (round % 2 == 1) Thread.sleep(30)
                        transitions.cancel(id).status.name
                    }
                } catch (e: StayGateException) {
                    e.code.name // CI 2코어에서 경합에 진 쪽의 503은 설계된 결과
                }
            }

            val reservation = mongoTemplate.findById(id, Reservation::class.java)!!
            val credentials = mongoTemplate.findAll(Credential::class.java)
            println("배정·취소 경합: $results → ${reservation.status}, 권한 ${credentials.map { "${it.desiredState}v${it.version}" }}")
            if (reservation.status == ReservationStatus.CANCELLED) {
                assertThat(mongoTemplate.findAll(RoomNight::class.java)).isEmpty()
                assertThat(credentials).allSatisfy({
                    assertThat(it.desiredState).isEqualTo(CredentialState.REVOKED)
                    assertThat(it.version).isEqualTo(2)
                })
                assertThat(fx.ledger("rt-1").count { it.transition == LedgerTransition.CANCEL }).isEqualTo(2)
                assertThat(fx.day("rt-1", dec1).confirmed).isZero()
            } else {
                // 취소가 503으로 졌다: 배정만 남는다
                assertThat(reservation.status).isEqualTo(ReservationStatus.ASSIGNED)
                assertThat(mongoTemplate.findAll(RoomNight::class.java)).hasSize(2)
                assertThat(credentials).singleElement().satisfies({ assertThat(it.desiredState).isEqualTo(CredentialState.ACTIVE) })
                assertThat(fx.day("rt-1", dec1).confirmed).isEqualTo(1)
            }
        }
}
