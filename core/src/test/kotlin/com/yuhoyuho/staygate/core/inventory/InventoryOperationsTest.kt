package com.yuhoyuho.staygate.core.inventory

import com.yuhoyuho.staygate.core.common.tx.TxRunner
import com.yuhoyuho.staygate.core.support.IntegrationTest
import com.yuhoyuho.staygate.core.support.IntegrationTestBase
import io.micrometer.core.instrument.MeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.data.domain.Sort
import org.springframework.data.mongodb.core.query.Criteria
import org.springframework.data.mongodb.core.query.Query
import java.time.Instant
import java.time.LocalDate

@IntegrationTest
class InventoryOperationsTest(
    @Autowired private val inventory: InventoryOperations,
    @Autowired private val txRunner: TxRunner,
    @Autowired private val meterRegistry: MeterRegistry,
) : IntegrationTestBase() {

    private val roomType = "deluxe"
    private val day = LocalDate.of(2026, 12, 24)
    private val at = Instant.parse("2026-12-01T03:00:00Z")

    private fun day() = inventory.find(roomType, day)!!

    private fun ledger(): List<InventoryLedgerEntry> = mongoTemplate.find(
        Query(Criteria.where("roomTypeId").`is`(roomType).and("date").`is`(StayDates.key(day))).with(Sort.by("version")),
        InventoryLedgerEntry::class.java,
    )

    @Test
    fun `시드는 version 0이고 원장을 남기지 않는다`() {
        inventory.seed("p1", roomType, listOf(day), total = 10)

        assertThat(day()).extracting("total", "held", "confirmed", "version").containsExactly(10, 0, 0, 0L)
        assertThat(ledger()).isEmpty()
    }

    @Test
    fun `재고가 남아 있으면 held를 1 늘리고 버전을 올린다`() {
        inventory.seed("p1", roomType, listOf(day), total = 2)

        val held = inventory.hold(roomType, day, "r1", at)

        assertThat(held).isTrue()
        assertThat(day()).extracting("held", "confirmed", "version").containsExactly(1, 0, 1L)
    }

    @Test
    fun `held와 confirmed 합이 total이면 차감하지 않고 실패를 알린다`() {
        inventory.seed("p1", roomType, listOf(day), total = 1)
        inventory.hold(roomType, day, "r1", at)

        val second = inventory.hold(roomType, day, "r2", at)

        assertThat(second).isFalse()
        assertThat(day()).extracting("held", "version").containsExactly(1, 1L)
        assertThat(ledger()).hasSize(1)
    }

    @Test
    fun `재고 문서가 없는 날짜는 차감 실패로 본다`() {
        assertThat(inventory.hold(roomType, day, "r1", at)).isFalse()
        assertThat(inventory.find(roomType, day)).isNull()
    }

    @Test
    fun `확정은 held를 confirmed로 옮기고 버전을 올린다`() {
        inventory.seed("p1", roomType, listOf(day), total = 2)
        inventory.hold(roomType, day, "r1", at)

        inventory.confirm(roomType, day, "r1", at)

        assertThat(day()).extracting("held", "confirmed", "version").containsExactly(0, 1, 2L)
    }

    @Test
    fun `반환은 held 또는 confirmed를 하나 줄인다`() {
        inventory.seed("p1", roomType, listOf(day), total = 3)
        inventory.hold(roomType, day, "r1", at)
        inventory.hold(roomType, day, "r2", at)
        inventory.confirm(roomType, day, "r2", at)

        inventory.releaseHeld(roomType, day, "r1", LedgerTransition.EXPIRE, at)
        inventory.releaseConfirmed(roomType, day, "r2", at)

        assertThat(day()).extracting("held", "confirmed", "version").containsExactly(0, 0, 5L)
    }

    @Test
    fun `값이 바뀔 때마다 같은 버전으로 원장을 한 건씩 남긴다`() {
        inventory.seed("p1", roomType, listOf(day), total = 2)
        inventory.hold(roomType, day, "r1", at)
        inventory.confirm(roomType, day, "r1", at)
        inventory.releaseConfirmed(roomType, day, "r1", at)

        val entries = ledger()

        assertThat(entries.map { it.version }).containsExactly(1L, 2L, 3L)
        assertThat(entries.map { Triple(it.transition, it.heldDelta, it.confirmedDelta) }).containsExactly(
            Triple(LedgerTransition.HOLD, 1, 0),
            Triple(LedgerTransition.CONFIRM, -1, 1),
            Triple(LedgerTransition.CANCEL, 0, -1),
        )
        assertThat(entries).allSatisfy { assertThat(it.reservationId).isEqualTo("r1") }
        assertThat(entries).hasSize(day().version.toInt())
    }

    @Test
    fun `held가 없는데 반환하면 불변식 위반으로 실패하고 아무것도 바꾸지 않는다`() {
        inventory.seed("p1", roomType, listOf(day), total = 2)
        val before = meterRegistry.counter("staygate.invariant.violations", "check", "inventory_guard").count()

        assertThatThrownBy { inventory.releaseHeld(roomType, day, "r1", LedgerTransition.CANCEL, at) }
            .isInstanceOf(InventoryInvariantViolation::class.java)
        assertThatThrownBy { inventory.confirm(roomType, day, "r1", at) }
            .isInstanceOf(InventoryInvariantViolation::class.java)

        assertThat(day()).extracting("held", "confirmed", "version").containsExactly(0, 0, 0L)
        assertThat(ledger()).isEmpty()
        assertThat(meterRegistry.counter("staygate.invariant.violations", "check", "inventory_guard").count())
            .isEqualTo(before + 2)
    }

    @Test
    fun `트랜잭션이 롤백되면 재고와 원장 변경도 함께 사라진다`() {
        inventory.seed("p1", roomType, listOf(day), total = 2)

        assertThatThrownBy {
            txRunner.run("test") {
                inventory.hold(roomType, day, "r1", at)
                error("뒤 단계 실패")
            }
        }.isInstanceOf(IllegalStateException::class.java)

        assertThat(day()).extracting("held", "version").containsExactly(0, 0L)
        assertThat(ledger()).isEmpty()
    }
}
