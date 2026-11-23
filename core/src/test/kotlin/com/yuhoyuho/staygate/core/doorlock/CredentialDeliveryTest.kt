package com.yuhoyuho.staygate.core.doorlock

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
import io.micrometer.core.instrument.MeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.data.mongodb.core.query.Criteria
import org.springframework.data.mongodb.core.query.Query
import java.time.Duration
import java.time.LocalDate

/**
 * 도어락 전달 (ADR 0013-4·8·9, 구현 명세 5.3). 권한 변경은 Phase 2 전달 경로(디스패처 → 전달 작업 → 워커)로 도어락에 간다.
 * 판정은 core DB(권한·전달 작업)와 도어락 시뮬레이터 상태(/admin/credentials·/admin/stats)를 직접 읽어서 한다.
 */
@DoorlockDeliveryTest
class CredentialDeliveryTest(
    @Autowired private val holds: HoldService,
    @Autowired private val transitions: TransitionService,
    @Autowired private val rooms: RoomAssignmentWorker,
    @Autowired private val dispatcher: OutboxDispatcher,
    @Autowired private val worker: DeliveryWorker,
    @Autowired private val doorlock: DoorlockSimulator,
    @Autowired private val meterRegistry: MeterRegistry,
    @Autowired private val fx: Fixtures,
) : IntegrationTestBase() {

    private val dec1 = LocalDate.of(2026, 12, 1)

    @BeforeEach
    fun 도어락_초기화() {
        doorlock.reset()
    }

    /** 오늘 체크인 2박 예약을 확정·배정한다. (reservationId, credentialId) */
    private fun assigned(): Pair<String, String> {
        fx.room("rt-1", dec1, days = 2, total = 1)
        fx.rooms("rt-1", count = 1)
        val id = holds.hold(HoldCommand("c1", "k1", fx.quote("rt-1", dec1, dec1.plusDays(2)).quoteId)).body.reservationId
        transitions.confirm(id)
        assertThat(rooms.runOnce()).isEqualTo(1)
        return id to "$id:rt-1-01"
    }

    private fun deliver(): Int {
        dispatcher.runOnce()
        return worker.runOnce(DoorlockApiPaths.DESTINATION)
    }

    private fun job(credentialId: String): OutboxDelivery = mongoTemplate.findOne(
        Query(Criteria.where("destination").`is`(DoorlockApiPaths.DESTINATION).and("resourceType").`is`(ResourceType.CREDENTIAL).and("resourceKey").`is`(credentialId)),
        OutboxDelivery::class.java,
    )!!

    private fun credential(credentialId: String) = mongoTemplate.findById(credentialId, Credential::class.java)!!

    @Test
    fun `배정한 권한은 도어락에 v1 ACTIVE로 반영되고 발급 확인 시각이 남는다`() {
        val (_, credentialId) = assigned()

        assertThat(deliver()).isEqualTo(1)

        val entry = checkNotNull(doorlock.credentials()[credentialId]) { "도어락에 권한이 없습니다" }
        assertThat(entry.get("state").asString()).isEqualTo("ACTIVE")
        assertThat(entry.get("appliedVersion").asLong()).isEqualTo(1)
        assertThat(entry.get("deviceId").asString()).isEqualTo("dl-rt-1-01")
        assertThat(entry.get("validFrom").asString()).isEqualTo("2026-12-01T06:00:00Z")
        assertThat(entry.get("validUntil").asString()).isEqualTo("2026-12-03T02:00:00Z")
        assertThat(job(credentialId).status).isEqualTo(DeliveryStatus.DONE)
        assertThat(credential(credentialId).issueConfirmedAt).isEqualTo(clock.instant())
    }

    @Test
    fun `발급 v1이 늦게 도착해도 회수 v2가 이긴다 - 되살아난 권한 0`() {
        val (id, credentialId) = assigned()
        // v1은 지금 실패로 응답하고 나중에 도착한다 (네트워크에서 늦어진 명령)
        doorlock.faults("""{"delayedApplyRate":1.0,"applyDelayMs":600000}""")
        deliver()
        assertThat(job(credentialId).status).isEqualTo(DeliveryStatus.PENDING)
        assertThat(doorlock.credentials()).doesNotContainKey(credentialId)

        doorlock.clearFaults()
        clock.advance(Duration.ofMinutes(1)) // 재시도 백오프(최대 30초) 지남
        transitions.cancel(id)
        deliver() // 워커는 최신 상태(v2 REVOKED)를 보낸다

        assertThat(doorlock.credentials()[credentialId]!!.get("state").asString()).isEqualTo("REVOKED")
        assertThat(doorlock.flushDelayed()).isEqualTo(1) // 늦은 v1 도착

        val entry = doorlock.credentials()[credentialId]!!
        assertThat(entry.get("state").asString()).isEqualTo("REVOKED")
        assertThat(entry.get("appliedVersion").asLong()).isEqualTo(2)
        assertThat(doorlock.stats().get("resurrections").asLong()).isZero()
        assertThat(doorlock.stats().get("stale").asLong()).isEqualTo(1)
        assertThat(doorlock.access("dl-rt-1-01", credentialId, "2026-12-02T00:00:00Z").get("granted").asBoolean()).isFalse()
        assertThat(job(credentialId)).satisfies({
            assertThat(it.status).isEqualTo(DeliveryStatus.DONE)
            assertThat(it.sentVersion).isEqualTo(2)
        })
        assertThat(credential(credentialId).revokeConfirmedAt).isEqualTo(clock.instant())
        assertThat(meterRegistry.find("staygate.doorlock.revoke.confirmation").timer()?.count()).isEqualTo(1)
    }

    @Test
    fun `응답이 유실되어 다시 보내도 도어락 적용은 한 번이다`() {
        val (_, credentialId) = assigned()
        doorlock.faults("""{"responseLossRate":1.0,"lossDelayMs":2000}""") // 적용 후 응답만 늦춘다 → core 읽기 타임아웃 1초
        deliver()
        assertThat(job(credentialId).status).isEqualTo(DeliveryStatus.PENDING)

        doorlock.clearFaults()
        clock.advance(Duration.ofMinutes(1))
        deliver()

        assertThat(job(credentialId).status).isEqualTo(DeliveryStatus.DONE)
        val stats = doorlock.stats()
        assertThat(stats.get("applied").asLong()).isEqualTo(1)
        assertThat(stats.get("replayed").asLong()).isEqualTo(1)
        assertThat(stats.get("duplicateApplies").asLong()).isZero()
    }
}
