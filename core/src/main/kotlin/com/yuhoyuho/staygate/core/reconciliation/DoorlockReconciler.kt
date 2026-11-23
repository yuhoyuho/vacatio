package com.yuhoyuho.staygate.core.reconciliation

import com.yuhoyuho.staygate.contracts.channel.ResourceType
import com.yuhoyuho.staygate.contracts.doorlock.CredentialState
import com.yuhoyuho.staygate.contracts.doorlock.DoorlockApiPaths
import com.yuhoyuho.staygate.core.common.time.nowMillis
import com.yuhoyuho.staygate.core.credential.Credential
import com.yuhoyuho.staygate.core.doorlock.CredentialSnapshot
import com.yuhoyuho.staygate.core.doorlock.DoorlockPort
import com.yuhoyuho.staygate.core.doorlock.DoorlockProperties
import com.yuhoyuho.staygate.core.outbox.DeliveryStore
import com.yuhoyuho.staygate.core.outbox.Reopen
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Tag
import org.slf4j.LoggerFactory
import org.springframework.data.mongodb.core.MongoTemplate
import org.springframework.data.mongodb.core.query.Criteria
import org.springframework.data.mongodb.core.query.Query
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * 도어락 대사 (PLAN 4절 `@Scheduled` 1분, ADR 0013, 구현 명세 6절). core `credentials`와 도어락 스냅샷(묘비 포함)을 비교해
 * 불일치한 권한의 전달 작업을 다시 연다. **직접 보내지 않는다** (채널 대사와 같은 원칙).
 * - 대상: 유효기간이 끝난 지 하루가 안 된 권한 (끝난 지 오래된 권한은 도어락이 지워도 노출이 없다)
 * - missing: 도어락에 없음(상태 유실 등) → sentVersion -1로 다시 열기 / lagging: 반영 버전 < core 버전 → 다시 열기
 * - corrupt: 같은 버전인데 상태·유효기간·도어락이 다름 → 자동 보정하지 않고 로그·지표 (ADR 0008-9)
 * - unknown: 도어락에만 있는 ACTIVE → core가 만들거나 지우지 않는다. 운영자 확인 대상 (로그·지표)
 * 결과는 채널 대사와 같은 `reconciliation_runs`에 대상 이름 doorlock으로 남는다.
 */
@Component
class DoorlockReconciler(
    private val mongoTemplate: MongoTemplate,
    private val properties: DoorlockProperties,
    private val port: DoorlockPort,
    private val deliveries: DeliveryStore,
    private val meterRegistry: MeterRegistry,
    private val clock: Clock,
) {
    private val gauges = ConcurrentHashMap<String, AtomicLong>()

    @Scheduled(
        fixedDelayString = "\${staygate.reconciliation.doorlock-interval:1m}",
        initialDelayString = "\${staygate.reconciliation.initial-delay:5s}",
    )
    fun scheduled() {
        if (properties.enabled) runOnce(ReconciliationTrigger.SCHEDULED)
    }

    @Synchronized
    fun runOnce(trigger: ReconciliationTrigger): ReconciliationRun {
        val startedAt = clock.nowMillis()
        val result = reconcile(startedAt)
        val run = ReconciliationRun(UUID.randomUUID().toString(), trigger, startedAt, clock.nowMillis(), listOf(result))
        mongoTemplate.insert(run)
        return run
    }

    private fun reconcile(now: Instant): ChannelResult {
        // 이 시각 뒤에 갱신된 전달 작업은 다시 열지 않는다 (스냅샷 뒤에 워커가 이미 반영했을 수 있다)
        val snapshotAt = now
        val snapshot = when (val result = port.snapshot()) {
            is CredentialSnapshot.Entries -> result.entries.associateBy { it.credentialId }
            is CredentialSnapshot.Failed -> {
                log.warn("도어락 대사 조회 실패 {}: {}", result.kind, result.detail)
                meterRegistry.counter("staygate.reconciliation.errors", "channel", DESTINATION).increment()
                return ChannelResult(DESTINATION, 0, 0, 0, 0, 0, "${result.kind}: ${result.detail}")
            }
        }
        val credentials = mongoTemplate.find(Query(Criteria.where("validUntil").gt(now.minus(KEEP_AFTER_VALID_UNTIL))), Credential::class.java)
        var missing = 0
        var lagging = 0
        var corrupt = 0
        val toReopen = mutableListOf<Reopen>()
        credentials.forEach { c ->
            val entry = snapshot[c.credentialId]
            val sentVersion: Long? = when {
                entry == null -> {
                    missing++
                    -1L
                }
                entry.appliedVersion < c.version -> {
                    lagging++
                    entry.appliedVersion
                }
                // 도어락이 앞서 있다: 권한을 읽은 뒤의 변경이 이미 반영됐다 (트래픽 중 경합)
                entry.appliedVersion > c.version -> null
                entry.state != c.desiredState || entry.deviceId != c.deviceId ||
                    entry.validFrom != c.validFrom.toString() || entry.validUntil != c.validUntil.toString() -> {
                    corrupt++
                    log.error(
                        "도어락 권한 불일치(같은 버전 다른 값, 자동 보정 안 함) credentialId={} v{} core={} 도어락={}",
                        c.credentialId, c.version, c.desiredState, entry.state,
                    )
                    null
                }
                else -> null
            }
            if (sentVersion != null) toReopen += Reopen(c.credentialId, c.version, sentVersion)
        }
        val known = mongoTemplate.find(
            Query(Criteria.where("_id").`in`(snapshot.values.filter { it.state == CredentialState.ACTIVE }.map { it.credentialId })).apply { fields().include("_id") },
            org.bson.Document::class.java,
            Credential.COLLECTION,
        ).mapTo(mutableSetOf()) { it.getString("_id") }
        val unknown = snapshot.values.filter { it.state == CredentialState.ACTIVE && it.credentialId !in known }
        unknown.forEach { log.error("도어락에만 있는 활성 권한 (core에 없음, 운영자 확인) credentialId={} deviceId={}", it.credentialId, it.deviceId) }

        val reopened = deliveries.reopenAll(DESTINATION, ResourceType.CREDENTIAL, toReopen, clock.nowMillis(), snapshotAt)
        gauge("missing").set(missing.toLong())
        gauge("lagging").set(lagging.toLong())
        gauge("corrupt").set(corrupt.toLong())
        gauge("unknown").set(unknown.size.toLong())
        if (reopened > 0) meterRegistry.counter("staygate.reconciliation.reopened", "channel", DESTINATION).increment(reopened.toDouble())
        return ChannelResult(DESTINATION, credentials.size, missing, lagging, corrupt, reopened, unknown = unknown.size)
    }

    private fun gauge(kind: String): AtomicLong = gauges.computeIfAbsent(kind) {
        val value = AtomicLong()
        meterRegistry.gauge("staygate.reconciliation.mismatches", listOf(Tag.of("channel", DESTINATION), Tag.of("kind", kind)), value) { it.get().toDouble() }
        value
    }

    private companion object {
        const val DESTINATION = DoorlockApiPaths.DESTINATION
        val KEEP_AFTER_VALID_UNTIL: Duration = Duration.ofDays(1)
        val log = LoggerFactory.getLogger(DoorlockReconciler::class.java)
    }
}
