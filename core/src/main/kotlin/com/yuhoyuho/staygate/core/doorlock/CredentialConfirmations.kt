package com.yuhoyuho.staygate.core.doorlock

import com.yuhoyuho.staygate.contracts.doorlock.CredentialState
import com.yuhoyuho.staygate.core.credential.Credential
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Timer
import org.slf4j.LoggerFactory
import org.springframework.data.mongodb.core.FindAndModifyOptions
import org.springframework.data.mongodb.core.MongoTemplate
import org.springframework.data.mongodb.core.query.Criteria
import org.springframework.data.mongodb.core.query.Query
import org.springframework.data.mongodb.core.query.Update
import org.springframework.stereotype.Component
import java.time.Duration
import java.time.Instant

/**
 * 도어락 반영 확인 시각 기록 (ADR 0013-9). 전달 워커가 권한 결과를 기록한 직후 부른다.
 * 도어락이 [confirmedVersion] 이상을 반영했다면 그 권한의 현재 상태(발급·회수)가 처음 확인된 시각을 남긴다 (이미 있으면 그대로).
 * - 발급 확인: `desiredState == ACTIVE && version <= 확인 버전 && issueConfirmedAt == null`
 * - 회수 확인: `desiredState == REVOKED && version <= 확인 버전 && revokeConfirmedAt == null` → 회수 확인 지연 = 지금 − revokeRequestedAt
 * 실패해도 전달 결과는 이미 기록됐으므로 예외를 올리지 않는다 (다음 확인·회수 감시가 다시 본다).
 */
@Component
class CredentialConfirmations(private val mongoTemplate: MongoTemplate, meterRegistry: MeterRegistry) {

    private val issue = timer(meterRegistry, "staygate.doorlock.issue.confirmation")
    private val revoke = timer(meterRegistry, "staygate.doorlock.revoke.confirmation")

    fun record(confirmed: Map<String, Long>, now: Instant) {
        confirmed.forEach { (credentialId, version) ->
            try {
                mark(credentialId, version, CredentialState.ACTIVE, "issueConfirmedAt", now)?.let { issue.record(between(it.issuedAt, now)) }
                mark(credentialId, version, CredentialState.REVOKED, "revokeConfirmedAt", now)?.let { c ->
                    c.revokeRequestedAt?.let { revoke.record(between(it, now)) }
                }
            } catch (e: RuntimeException) {
                log.warn("도어락 반영 확인 기록 실패 credentialId={}", credentialId, e)
            }
        }
    }

    private fun mark(credentialId: String, version: Long, state: CredentialState, field: String, now: Instant): Credential? = mongoTemplate.findAndModify(
        Query(
            Criteria.where("_id").`is`(credentialId).and("desiredState").`is`(state).and("version").lte(version).and(field).`is`(null),
        ),
        Update().set(field, now),
        FindAndModifyOptions.options().returnNew(true),
        Credential::class.java,
    )

    private fun between(from: Instant, to: Instant) = Duration.between(from, to).coerceAtLeast(Duration.ZERO)

    private companion object {
        val log = LoggerFactory.getLogger(CredentialConfirmations::class.java)

        // 경보 2분·수동 큐 15분 경계 (PLAN 5.5)와 진행성 판정 5분 경계를 버킷에 넣는다
        fun timer(registry: MeterRegistry, name: String): Timer = Timer.builder(name).publishPercentileHistogram()
            .serviceLevelObjectives(Duration.ofMinutes(2), Duration.ofMinutes(5), Duration.ofMinutes(15)).register(registry)
    }
}
