package com.yuhoyuho.staygate.core.reservation

import com.yuhoyuho.staygate.core.common.error.ErrorCode
import com.yuhoyuho.staygate.core.common.error.StayGateException
import com.yuhoyuho.staygate.core.inventory.LedgerTransition
import com.yuhoyuho.staygate.core.outbox.AggregateType
import com.yuhoyuho.staygate.core.support.Fixtures
import com.yuhoyuho.staygate.core.support.IntegrationTest
import com.yuhoyuho.staygate.core.support.IntegrationTestBase
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import java.time.Duration
import java.time.LocalDate

/** PLAN 5.2: 모든 전이는 현재 상태 조건부 갱신, 성공할 때만 재고 이동·원장·Outbox, version += 1. */
@IntegrationTest
class ReservationTransitionTest(
    @Autowired private val holds: HoldService,
    @Autowired private val transitions: TransitionService,
    @Autowired private val expiry: ExpiryWorker,
    @Autowired private val fx: Fixtures,
) : IntegrationTestBase() {

    private val roomType = "deluxe"
    private val checkIn = LocalDate.of(2026, 12, 24)
    private val checkOut = LocalDate.of(2026, 12, 26)
    private lateinit var quoteId: String

    @BeforeEach
    fun 준비() {
        fx.room(roomType, checkIn, days = 2, total = 5)
        quoteId = fx.quote(roomType, checkIn, checkOut).quoteId
    }

    private fun newHold(key: String = "k1") = holds.hold(HoldCommand("c1", key, quoteId)).body.reservationId

    private fun counters() = fx.dates(checkIn, checkOut).map { fx.day(roomType, LocalDate.parse(it)).let { d -> d.held to d.confirmed } }

    private fun ledgerOf(id: String) = fx.ledger(roomType).filter { it.reservationId == id }.map { it.transition }

    private fun assertCode(code: ErrorCode, block: () -> Unit) =
        assertThatThrownBy(block).isInstanceOfSatisfying(StayGateException::class.java) { assertThat(it.code).isEqualTo(code) }

    @Test
    fun `확정하면 CONFIRMED가 되고 숙박일마다 held가 confirmed로 옮겨진다`() {
        val id = newHold()

        val confirmed = transitions.confirm(id)

        assertThat(confirmed.status).isEqualTo(ReservationStatus.CONFIRMED)
        assertThat(confirmed.version).isEqualTo(2L)
        assertThat(counters()).containsOnly(0 to 1)
        assertThat(ledgerOf(id)).containsExactlyInAnyOrder(LedgerTransition.HOLD, LedgerTransition.HOLD, LedgerTransition.CONFIRM, LedgerTransition.CONFIRM)
        assertThat(fx.outbox().filter { it.aggregateType == AggregateType.RESERVATION && it.aggregateKey == id }.map { it.aggregateVersion })
            .containsExactly(1L, 2L)
    }

    @Test
    fun `이미 확정된 예약을 다시 확정하면 아무것도 바꾸지 않고 현재 상태를 돌려준다`() {
        val id = newHold()
        transitions.confirm(id)

        val again = transitions.confirm(id)

        assertThat(again.version).isEqualTo(2L)
        assertThat(counters()).containsOnly(0 to 1)
        assertThat(ledgerOf(id)).hasSize(4)
    }

    @Test
    fun `만료 시각이 지난 HOLD는 확정할 수 없다 - 409 HOLD_EXPIRED`() {
        val id = newHold()
        clock.advance(Duration.ofMinutes(10)) // expiresAt == now

        assertCode(ErrorCode.HOLD_EXPIRED) { transitions.confirm(id) }
        assertThat(counters()).containsOnly(1 to 0)
    }

    @Test
    fun `HOLD를 취소하면 held를 반환하고 CONFIRMED를 취소하면 confirmed를 반환한다`() {
        val held = newHold("k1")
        val confirmed = newHold("k2").also { transitions.confirm(it) }

        transitions.cancel(held)
        transitions.cancel(confirmed)

        assertThat(counters()).containsOnly(0 to 0)
        assertThat(ledgerOf(held)).containsExactlyInAnyOrder(LedgerTransition.HOLD, LedgerTransition.HOLD, LedgerTransition.CANCEL, LedgerTransition.CANCEL)
        assertThat(fx.ledger(roomType).filter { it.reservationId == confirmed && it.transition == LedgerTransition.CANCEL })
            .allSatisfy { assertThat(it.confirmedDelta).isEqualTo(-1) }
    }

    @Test
    fun `취소를 반복해도 재고는 한 번만 반환된다`() {
        val id = newHold()

        repeat(5) { transitions.cancel(id) }

        assertThat(transitions.cancel(id).status).isEqualTo(ReservationStatus.CANCELLED)
        assertThat(counters()).containsOnly(0 to 0)
        assertThat(ledgerOf(id).count { it == LedgerTransition.CANCEL }).isEqualTo(2) // 숙박일 2일 × 1회
    }

    @Test
    fun `만료 워커는 만료 시각이 지난 HOLD만 EXPIRED로 바꾸고 재고를 반환한다`() {
        val old = newHold("k1")
        clock.advance(Duration.ofMinutes(5))
        val fresh = newHold("k2")
        clock.advance(Duration.ofMinutes(5)) // old: expiresAt == now, fresh: 5분 남음

        val expired = expiry.runOnce()

        assertThat(expired).isEqualTo(1)
        assertThat(fx.reservations().associate { it.reservationId to it.status })
            .containsEntry(old, ReservationStatus.EXPIRED).containsEntry(fresh, ReservationStatus.HOLD)
        assertThat(counters()).containsOnly(1 to 0)
        assertThat(ledgerOf(old).count { it == LedgerTransition.EXPIRE }).isEqualTo(2)
    }

    @Test
    fun `만료 워커를 여러 번 돌려도 재고는 한 번만 반환된다`() {
        val id = newHold()
        clock.advance(Duration.ofMinutes(10))

        repeat(3) { expiry.runOnce() }

        assertThat(counters()).containsOnly(0 to 0)
        assertThat(ledgerOf(id).count { it == LedgerTransition.EXPIRE }).isEqualTo(2)
    }

    @Test
    fun `만료되거나 취소된 예약은 확정할 수 없고 만료된 예약은 취소할 수 없다 - 409 INVALID_TRANSITION`() {
        val expired = newHold("k1")
        val cancelled = newHold("k2").also { transitions.cancel(it) }
        clock.advance(Duration.ofMinutes(10))
        expiry.runOnce()

        assertCode(ErrorCode.INVALID_TRANSITION) { transitions.confirm(expired) }
        assertCode(ErrorCode.INVALID_TRANSITION) { transitions.confirm(cancelled) }
        assertCode(ErrorCode.INVALID_TRANSITION) { transitions.cancel(expired) }
    }

    @Test
    fun `없는 예약은 404 RESERVATION_NOT_FOUND다`() {
        assertCode(ErrorCode.RESERVATION_NOT_FOUND) { transitions.confirm("nope") }
        assertCode(ErrorCode.RESERVATION_NOT_FOUND) { transitions.cancel("nope") }
    }

    @Test
    fun `원장 건수는 항상 재고 버전과 같다`() {
        val a = newHold("k1")
        newHold("k2").also { transitions.confirm(it); transitions.cancel(it) }
        transitions.confirm(a)

        fx.dates(checkIn, checkOut).forEach { date ->
            val day = fx.day(roomType, LocalDate.parse(date))
            assertThat(fx.ledger(roomType).count { it.date == date }.toLong()).isEqualTo(day.version)
        }
    }
}
