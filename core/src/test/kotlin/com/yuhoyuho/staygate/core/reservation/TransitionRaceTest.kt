package com.yuhoyuho.staygate.core.reservation

import com.yuhoyuho.staygate.core.common.error.ErrorCode
import com.yuhoyuho.staygate.core.common.error.StayGateException
import com.yuhoyuho.staygate.core.inventory.LedgerTransition
import com.yuhoyuho.staygate.core.support.Concurrency
import com.yuhoyuho.staygate.core.support.Fixtures
import com.yuhoyuho.staygate.core.support.IntegrationTest
import com.yuhoyuho.staygate.core.support.IntegrationTestBase
import com.yuhoyuho.staygate.core.support.Stress
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.TestFactory
import org.springframework.beans.factory.annotation.Autowired
import java.time.Instant
import java.time.LocalDate
import java.util.concurrent.atomic.AtomicInteger

/**
 * PLAN 6절 Phase 1 검증:
 * - 확정 요청과 만료 워커 동시 실행 → 둘 중 하나만 성공, 재고 이중 반환 0
 * - 취소·만료 중복 실행 → 재고 반환 정확히 1회
 *
 * 확정은 `expiresAt > now`, 만료는 `expiresAt <= now`가 조건이다. 실제로는 두 요청이 서로 다른 시각을 읽어
 * 둘 다 시간 조건을 통과할 수 있으므로, 각 호출에 그 시각을 직접 넘겨 상태 조건(HOLD)만으로 경합하게 만든다.
 * 예약마다 객실 타입을 달리해 재고 문서 쓰기 충돌이 아닌 **상태 경합**만 본다 (재고 경합은 HoldConcurrencyTest).
 */
@IntegrationTest
class TransitionRaceTest(
    @Autowired private val holds: HoldService,
    @Autowired private val transitions: TransitionService,
    @Autowired private val fx: Fixtures,
) : IntegrationTestBase() {

    private val checkIn = LocalDate.of(2026, 12, 24)

    private fun holdsFor(count: Int): List<Pair<String, String>> = (0 until count).map { i ->
        val roomType = "rt-$i"
        fx.room(roomType, checkIn, days = 2, total = 1)
        val quote = fx.quote(roomType, checkIn, checkIn.plusDays(2))
        roomType to holds.hold(HoldCommand("c1", "k-$i", quote.quoteId)).body.reservationId
    }

    private fun expiresAt(id: String): Instant = fx.reservations().first { it.reservationId == id }.expiresAt!!

    private val retryLater = AtomicInteger()

    /**
     * 같은 예약 문서를 두고 진 쪽은 이긴 쪽이 커밋할 때까지 WriteConflict를 받는다. 느린 러너(CI 2코어)에서는 재시도 3회를
     * 다 쓰고 503(RETRY_LATER)이 될 수 있고, 이는 설계된 동작이다(PLAN 5.3). 이긴 쪽은 객실 타입이 분리돼 다른 경쟁이 없으므로
     * 반드시 커밋된다 → "예약마다 정확히 하나 성공" 판정은 그대로 유효하다. 그 밖의 예외는 그대로 실패시킨다.
     */
    private fun expireOrRetryLater(id: String, now: Instant): Boolean = try {
        transitions.expire(id, now = now)
    } catch (e: StayGateException) {
        if (e.code != ErrorCode.RETRY_LATER) throw e
        retryLater.incrementAndGet()
        false
    }

    @TestFactory
    fun `확정과 만료가 동시에 오면 예약마다 정확히 하나만 성공하고 재고는 이중 반환되지 않는다`() =
        Stress.repeated("확정 vs 만료", reset = ::데이터와_시계_초기화) {
            val targets = holdsFor(40)
            val deadline = expiresAt(targets.first().second)

            val outcomes = Concurrency.run(tasks = targets.size * 2, threads = 16) { i ->
                val (_, id) = targets[i / 2]
                if (i % 2 == 0) {
                    runCatching { transitions.confirm(id, now = deadline.minusMillis(1)) }.isSuccess.let { "confirm" to (id to it) }
                } else {
                    expireOrRetryLater(id, deadline).let { "expire" to (id to it) }
                }
            }

            val confirmedIds = outcomes.filter { it.first == "confirm" && it.second.second }.map { it.second.first }.toSet()
            val expiredIds = outcomes.filter { it.first == "expire" && it.second.second }.map { it.second.first }.toSet()
            println("확정 vs 만료: 확정 ${confirmedIds.size}, 만료 ${expiredIds.size}, 만료 측 재시도 소진 ${retryLater.get()}")

            assertThat(confirmedIds intersect expiredIds).isEmpty()
            assertThat(confirmedIds + expiredIds).hasSize(targets.size)
            val statuses = fx.reservations().associate { it.reservationId to it.status }
            targets.forEach { (roomType, id) ->
                val ledger = fx.ledger(roomType).map { it.transition }
                if (id in confirmedIds) {
                    assertThat(statuses[id]).isEqualTo(ReservationStatus.CONFIRMED)
                    assertThat(ledger).containsExactlyInAnyOrder(*Array(2) { LedgerTransition.HOLD }, *Array(2) { LedgerTransition.CONFIRM })
                    assertThat(fx.day(roomType, checkIn)).extracting("held", "confirmed").containsExactly(0, 1)
                } else {
                    assertThat(statuses[id]).isEqualTo(ReservationStatus.EXPIRED)
                    assertThat(ledger).containsExactlyInAnyOrder(*Array(2) { LedgerTransition.HOLD }, *Array(2) { LedgerTransition.EXPIRE })
                    assertThat(fx.day(roomType, checkIn)).extracting("held", "confirmed").containsExactly(0, 0)
                }
            }
        }

    @TestFactory
    fun `취소와 만료를 여러 번 동시에 실행해도 재고는 예약마다 정확히 한 번 반환된다`() =
        Stress.repeated("취소·만료 중복", reset = ::데이터와_시계_초기화) {
            val targets = holdsFor(20)
            val deadline = expiresAt(targets.first().second)

            Concurrency.run(tasks = targets.size * 10, threads = 16) { i ->
                val (_, id) = targets[i / 10]
                if (i % 2 == 0) runCatching { transitions.cancel(id, now = deadline) } else runCatching { transitions.expire(id, now = deadline) }
            }

            targets.forEach { (roomType, _) ->
                val releases = fx.ledger(roomType).count { it.transition == LedgerTransition.CANCEL || it.transition == LedgerTransition.EXPIRE }
                assertThat(releases).`as`(roomType).isEqualTo(2) // 숙박일 2일 × 정확히 1회
                assertThat(fx.day(roomType, checkIn)).extracting("held", "confirmed").containsExactly(0, 0)
                assertThat(fx.day(roomType, checkIn.plusDays(1))).extracting("held", "confirmed").containsExactly(0, 0)
            }
            assertThat(fx.reservations().map { it.status }.toSet())
                .isSubsetOf(ReservationStatus.CANCELLED, ReservationStatus.EXPIRED)
        }
}
