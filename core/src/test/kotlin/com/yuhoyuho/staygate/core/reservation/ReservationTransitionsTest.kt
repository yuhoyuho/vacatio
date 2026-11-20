package com.yuhoyuho.staygate.core.reservation

import com.yuhoyuho.staygate.core.reservation.ReservationStatus.ASSIGNED
import com.yuhoyuho.staygate.core.reservation.ReservationStatus.CANCELLED
import com.yuhoyuho.staygate.core.reservation.ReservationStatus.CHECKED_IN
import com.yuhoyuho.staygate.core.reservation.ReservationStatus.CHECKED_OUT
import com.yuhoyuho.staygate.core.reservation.ReservationStatus.CONFIRMED
import com.yuhoyuho.staygate.core.reservation.ReservationStatus.EXPIRED
import com.yuhoyuho.staygate.core.reservation.ReservationStatus.HOLD
import com.yuhoyuho.staygate.core.reservation.ReservationStatus.PENDING_REVIEW
import com.yuhoyuho.staygate.core.reservation.ReservationStatus.RECEIVED
import com.yuhoyuho.staygate.core.reservation.ReservationStatus.REJECTED
import com.yuhoyuho.staygate.core.reservation.ReservationStatus.REJECTING
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/** PLAN 5.2 상태 머신 허용표 + ADR 0012-13(PENDING_REVIEW 중 외부 취소). 표에 없는 전이는 전부 거절한다. */
class ReservationTransitionsTest {

    private val expected = setOf(
        HOLD to CONFIRMED, HOLD to EXPIRED, HOLD to CANCELLED,
        CONFIRMED to ASSIGNED, CONFIRMED to CANCELLED,
        ASSIGNED to CHECKED_IN, ASSIGNED to CANCELLED,
        CHECKED_IN to CHECKED_OUT,
        RECEIVED to CONFIRMED, RECEIVED to PENDING_REVIEW,
        PENDING_REVIEW to CONFIRMED, PENDING_REVIEW to REJECTING, PENDING_REVIEW to CANCELLED,
        REJECTING to REJECTED,
    )

    @Test
    fun `허용표에 있는 전이만 허용한다`() {
        ReservationStatus.entries.forEach { from ->
            ReservationStatus.entries.forEach { to ->
                assertThat(ReservationTransitions.allowed(from, to)).`as`("$from → $to").isEqualTo((from to to) in expected)
            }
        }
    }

    @Test
    fun `종료 상태에서는 어디로도 가지 않는다`() {
        listOf(EXPIRED, CANCELLED, CHECKED_OUT, REJECTED).forEach { terminal ->
            assertThat(ReservationStatus.entries.filter { ReservationTransitions.allowed(terminal, it) }).`as`("$terminal").isEmpty()
        }
    }

    @Test
    fun `재고를 잡지 않은 상태에서 재고를 잡는 상태로 가는 전이는 재고를 새로 확보하는 전이뿐이다`() {
        // RECEIVED·PENDING_REVIEW → CONFIRMED (모델 B 재고 확보, Phase 3). 그 외에는 재고 없는 상태가 재고를 갖게 되지 않는다
        val acquiring = expected.filter { (from, to) -> !from.holdsInventory && to.holdsInventory }

        assertThat(acquiring).containsExactlyInAnyOrder(RECEIVED to CONFIRMED, PENDING_REVIEW to CONFIRMED)
    }
}
