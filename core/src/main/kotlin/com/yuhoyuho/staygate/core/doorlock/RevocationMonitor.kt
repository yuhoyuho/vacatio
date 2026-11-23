package com.yuhoyuho.staygate.core.doorlock

import com.yuhoyuho.staygate.contracts.doorlock.CredentialState
import com.yuhoyuho.staygate.core.common.time.nowMillis
import com.yuhoyuho.staygate.core.common.tx.TxRunner
import com.yuhoyuho.staygate.core.credential.Credential
import com.yuhoyuho.staygate.core.review.ReviewItem
import com.yuhoyuho.staygate.core.review.ReviewItemStore
import com.yuhoyuho.staygate.core.review.ReviewResolution
import com.yuhoyuho.staygate.core.review.ReviewStatus
import com.yuhoyuho.staygate.core.review.ReviewType
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Tag
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.dao.DuplicateKeyException
import org.springframework.data.mongodb.core.MongoTemplate
import org.springframework.data.mongodb.core.query.Criteria
import org.springframework.data.mongodb.core.query.Query
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.atomic.AtomicLong

/** 회수 감시 1회 결과. [expired]는 경보 대상 중 유효기간이 이미 끝난 권한 수 (도어락이 스스로 만료시킨다). */
data class RevocationReport(
    val unconfirmed: Int,
    val overAlert: Int,
    val overQueue: Int,
    val expired: Int,
    val queued: Int,
    val resolvedLate: Int,
)

/**
 * 취소·체크아웃 후 회수 확인 감시 (PLAN 5.5, ADR 0013-10, 구현 명세 5.4). 회수를 요청했는데(`desiredState=REVOKED`)
 * 도어락 반영 확인(`revokeConfirmedAt`)이 없는 권한의 경과 시간으로 판정한다. 전달 작업 상태(DLQ 등)가 아니라 경과 시간이 기준이다:
 * 재시도 대기 중이어도 그동안 문이 열린다.
 * - [alertAfter](2분) 초과 → 지표 `staygate.doorlock.revoke.unconfirmed{age=over_2m}` + WARN (권한 id만)
 * - [queueAfter](15분) 초과 → 리뷰 항목 DOORLOCK_REVOKE_UNCONFIRMED (예약마다 열린 항목 하나). 현장 조치 대상
 * - 확인된 권한의 열린 항목 → CONFIRMED_LATE로 자동 해소
 */
@Component
class RevocationMonitor(
    private val mongoTemplate: MongoTemplate,
    private val txRunner: TxRunner,
    private val reviews: ReviewItemStore,
    private val clock: Clock,
    meterRegistry: MeterRegistry,
    private val properties: DoorlockProperties,
    @Value("\${staygate.doorlock.revoke-alert-after:2m}") private val alertAfter: Duration,
    @Value("\${staygate.doorlock.revoke-queue-after:15m}") private val queueAfter: Duration,
) {
    private val over2 = AtomicLong()
    private val over15 = AtomicLong()
    private val expiredGauge = AtomicLong()

    init {
        meterRegistry.gauge("staygate.doorlock.revoke.unconfirmed", listOf(Tag.of("age", "over_2m")), over2) { it.get().toDouble() }
        meterRegistry.gauge("staygate.doorlock.revoke.unconfirmed", listOf(Tag.of("age", "over_15m")), over15) { it.get().toDouble() }
        meterRegistry.gauge("staygate.doorlock.revoke.unconfirmed.expired", expiredGauge) { it.get().toDouble() }
    }

    @Scheduled(fixedDelayString = "\${staygate.doorlock.revoke-monitor-interval:30s}")
    fun scheduled() {
        runOnce()
    }

    @Synchronized
    fun runOnce(): RevocationReport {
        // 도어락 연동이 꺼져 있으면 회수가 확인될 길이 없다 → 경보·큐가 영원히 쌓이지 않게 감시하지 않는다 (코드 리뷰)
        if (!properties.enabled) return RevocationReport(0, 0, 0, 0, 0, 0)
        val now = clock.nowMillis()
        val pending = mongoTemplate.find(
            Query(Criteria.where("desiredState").`is`(CredentialState.REVOKED).and("revokeConfirmedAt").`is`(null)),
            Credential::class.java,
        )
        fun age(c: Credential) = Duration.between(c.revokeRequestedAt ?: c.updatedAt, now)
        val alert = pending.filter { age(it) > alertAfter }
        val queue = pending.filter { age(it) > queueAfter }
        val expired = alert.count { !it.validUntil.isAfter(now) }
        over2.set(alert.size.toLong())
        over15.set(queue.size.toLong())
        expiredGauge.set(expired.toLong())
        if (alert.isNotEmpty()) {
            log.warn("회수 미확인 {}분 초과 {}건 (15분 초과 {}건): {}", alertAfter.toMinutes(), alert.size, queue.size, alert.take(20).map { it.credentialId })
        }
        val queued = queue.count { enqueue(it, now) }
        val resolved = resolveConfirmed(pending.mapTo(mutableSetOf()) { it.reservationId }, now)
        return RevocationReport(pending.size, alert.size, queue.size, expired, queued, resolved)
    }

    /** 예약마다 열린 항목 하나 (partial unique). 이미 열려 있으면 false. */
    private fun enqueue(credential: Credential, now: Instant): Boolean = try {
        txRunner.run("revoke-unconfirmed") {
            if (reviews.findOpen(credential.reservationId, ReviewType.DOORLOCK_REVOKE_UNCONFIRMED) != null) return@run false
            // 운영자가 현장 조치를 마친(acknowledge) 예약은 다시 열지 않는다. 경보 지표는 확인될 때까지 계속 센다
            if (reviews.wasAcknowledged(credential.reservationId, ReviewType.DOORLOCK_REVOKE_UNCONFIRMED)) return@run false
            val detail = "회수 요청 ${credential.revokeRequestedAt} 이후 도어락 확인 없음 credentialId=${credential.credentialId} " +
                "deviceId=${credential.deviceId} roomId=${credential.roomId} (현장에서 출입 차단 확인)"
            reviews.open(ReviewType.DOORLOCK_REVOKE_UNCONFIRMED, credential.reservationId, null, detail, now)
            log.warn("회수 미확인 {}분 초과 → 운영자 큐 등록 credentialId={}", queueAfter.toMinutes(), credential.credentialId)
            true
        }
    } catch (e: DuplicateKeyException) {
        false // 다른 실행이 먼저 만들었다
    }

    /** 열린 회수 미확인 항목 중, 그 예약의 회수가 이제 모두 확인된 것을 CONFIRMED_LATE로 닫는다. */
    private fun resolveConfirmed(stillPending: Set<String>, now: Instant): Int {
        val open = mongoTemplate.find(
            Query(Criteria.where("type").`is`(ReviewType.DOORLOCK_REVOKE_UNCONFIRMED).and("status").`is`(ReviewStatus.OPEN)),
            ReviewItem::class.java,
        )
        return open.filter { it.reservationId !in stillPending }
            .count { reviews.resolve(it.id, ReviewResolution.CONFIRMED_LATE, now) != null }
    }

    private companion object {
        val log = LoggerFactory.getLogger(RevocationMonitor::class.java)
    }
}
