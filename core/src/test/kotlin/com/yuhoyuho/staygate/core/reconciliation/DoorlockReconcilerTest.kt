package com.yuhoyuho.staygate.core.reconciliation

import com.yuhoyuho.staygate.contracts.channel.ResourceType
import com.yuhoyuho.staygate.contracts.doorlock.DoorlockApiPaths
import com.yuhoyuho.staygate.core.credential.Credential
import com.yuhoyuho.staygate.core.delivery.DeliveryWorker
import com.yuhoyuho.staygate.core.outbox.DeliveryStatus
import com.yuhoyuho.staygate.core.outbox.OutboxDelivery
import com.yuhoyuho.staygate.core.outbox.OutboxDispatcher
import com.yuhoyuho.staygate.core.reservation.HoldCommand
import com.yuhoyuho.staygate.core.reservation.HoldService
import com.yuhoyuho.staygate.core.reservation.TransitionService
import com.yuhoyuho.staygate.core.room.RoomAssignmentWorker
import com.yuhoyuho.staygate.core.support.DoorlockDeliveryTest
import com.yuhoyuho.staygate.core.support.DoorlockSimulator
import com.yuhoyuho.staygate.core.support.Fixtures
import com.yuhoyuho.staygate.core.support.IntegrationTestBase
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.data.mongodb.core.query.Criteria
import org.springframework.data.mongodb.core.query.Query
import java.time.Duration
import java.time.Instant
import java.time.LocalDate

/**
 * 도어락 대사 (ADR 0013, 구현 명세 6절). 도어락 스냅샷과 core 권한을 비교해 다시 열기만 하고 직접 보내지 않는다 (전송 경로는 워커 하나).
 * - missing(도어락에 없음) → sentVersion -1로 다시 열기 / lagging(반영 버전 < core) → 다시 열기
 * - corrupt(같은 버전, 다른 값)·unknown(도어락에만 있는 ACTIVE) → 보고만 한다
 */
@DoorlockDeliveryTest
class DoorlockReconcilerTest(
    @Autowired private val holds: HoldService,
    @Autowired private val transitions: TransitionService,
    @Autowired private val rooms: RoomAssignmentWorker,
    @Autowired private val dispatcher: OutboxDispatcher,
    @Autowired private val worker: DeliveryWorker,
    @Autowired private val reconciler: DoorlockReconciler,
    @Autowired private val doorlock: DoorlockSimulator,
    @Autowired private val fx: Fixtures,
) : IntegrationTestBase() {

    private val dec1 = LocalDate.of(2026, 12, 1)

    @BeforeEach
    fun 도어락_초기화() {
        doorlock.reset()
        fx.room("rt-1", dec1, days = 2, total = 2)
        fx.rooms("rt-1", count = 2)
    }

    /** 배정된 예약 두 건 (하나는 취소해 회수 v2). (활성 권한 id, 회수 권한 id) */
    private fun deliveredPair(): Pair<String, String> {
        val ids = (1..2).map { i ->
            holds.hold(HoldCommand("c1", "k$i", fx.quote("rt-1", dec1, dec1.plusDays(2)).quoteId)).body.reservationId.also { transitions.confirm(it) }
        }
        rooms.runOnce()
        transitions.cancel(ids[1])
        deliver()
        val credentials = mongoTemplate.findAll(Credential::class.java).associateBy { it.reservationId }
        return credentials.getValue(ids[0]).credentialId to credentials.getValue(ids[1]).credentialId
    }

    private fun deliver() {
        dispatcher.runOnce()
        worker.runOnce(DoorlockApiPaths.DESTINATION)
    }

    private fun job(credentialId: String): OutboxDelivery = mongoTemplate.findOne(
        Query(Criteria.where("destination").`is`(DoorlockApiPaths.DESTINATION).and("resourceType").`is`(ResourceType.CREDENTIAL).and("resourceKey").`is`(credentialId)),
        OutboxDelivery::class.java,
    )!!

    private fun result(run: ReconciliationRun) = run.channels.single { it.channel == DoorlockApiPaths.DESTINATION }

    @Test
    fun `도어락이 상태를 잃으면 대사가 다시 열어 활성 권한과 회수 묘비를 모두 복구한다`() {
        val (active, revoked) = deliveredPair()
        doorlock.reset() // 도어락 재시작 = 권한·묘비 유실

        val run = reconciler.runOnce(ReconciliationTrigger.MANUAL)

        assertThat(result(run)).satisfies({
            assertThat(it.missing).isEqualTo(2)
            assertThat(it.reopened).isEqualTo(2)
            assertThat(it.error).isNull()
        })
        assertThat(job(active).sentVersion).isEqualTo(-1)
        clock.advance(Duration.ofSeconds(1))
        deliver()
        val entries = doorlock.credentials()
        assertThat(entries.getValue(active).get("state").asString()).isEqualTo("ACTIVE")
        assertThat(entries.getValue(revoked).get("state").asString()).isEqualTo("REVOKED")
        assertThat(entries.getValue(revoked).get("appliedVersion").asLong()).isEqualTo(2)
        // 수렴 후 다시 대사하면 불일치 0
        assertThat(result(reconciler.runOnce(ReconciliationTrigger.MANUAL)).let { it.missing + it.lagging + it.corrupt }).isZero()
    }

    @Test
    fun `전면 장애 중에는 오류만 남기고 해제 후 DLQ까지 간 작업도 다시 열어 수렴한다`() {
        doorlock.faults("""{"outage":true}""")
        val (active, revoked) = deliveredPair()
        // 재시도를 다 써서 DLQ (최대 10회, 백오프 상한 30초)
        repeat(12) {
            clock.advance(Duration.ofMinutes(1))
            worker.runOnce(DoorlockApiPaths.DESTINATION)
        }
        assertThat(listOf(job(active).status, job(revoked).status)).containsOnly(DeliveryStatus.DLQ)
        assertThat(result(reconciler.runOnce(ReconciliationTrigger.MANUAL)).error).isNotNull()

        doorlock.clearFaults()
        clock.advance(Duration.ofSeconds(1))
        val run = reconciler.runOnce(ReconciliationTrigger.MANUAL)
        assertThat(result(run).reopened).isEqualTo(2)
        clock.advance(Duration.ofSeconds(1))
        deliver()

        assertThat(doorlock.credentials().getValue(active).get("state").asString()).isEqualTo("ACTIVE")
        assertThat(doorlock.credentials().getValue(revoked).get("state").asString()).isEqualTo("REVOKED")
        assertThat(listOf(job(active).status, job(revoked).status)).containsOnly(DeliveryStatus.DONE)
        assertThat(doorlock.stats().get("resurrections").asLong()).isZero()
    }

    @Test
    fun `도어락에만 있는 활성 권한은 보고만 하고 만들거나 지우지 않는다`() {
        deliveredPair()
        doorlock.putDirect(
            "stray:room-9",
            """{"commandId":"stray-1","deviceId":"dl-x","state":"ACTIVE","validFrom":"2026-12-01T06:00:00Z","validUntil":"2026-12-03T02:00:00Z","version":1}""",
        )

        val run = reconciler.runOnce(ReconciliationTrigger.MANUAL)

        assertThat(result(run).unknown).isEqualTo(1)
        assertThat(result(run).reopened).isZero()
        assertThat(mongoTemplate.find(Query(Criteria.where("resourceKey").`is`("stray:room-9")), OutboxDelivery::class.java)).isEmpty()
        assertThat(doorlock.credentials()).containsKey("stray:room-9")
    }

    @Test
    fun `유효기간이 끝난 지 하루가 넘은 권한은 대사하지 않는다`() {
        deliveredPair()
        doorlock.reset()
        clock.setTo(Instant.parse("2026-12-04T03:00:00Z")) // validUntil 12/3 02:00Z + 하루 초과

        val run = reconciler.runOnce(ReconciliationTrigger.MANUAL)

        assertThat(result(run).checked).isZero()
        assertThat(result(run).missing).isZero()
    }
}
