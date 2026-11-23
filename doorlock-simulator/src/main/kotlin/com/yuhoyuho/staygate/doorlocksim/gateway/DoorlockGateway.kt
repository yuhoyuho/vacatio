package com.yuhoyuho.staygate.doorlocksim.gateway

import com.yuhoyuho.staygate.contracts.ChannelSignature
import com.yuhoyuho.staygate.contracts.doorlock.CredentialApplyResponse
import com.yuhoyuho.staygate.contracts.doorlock.CredentialApplyResult
import com.yuhoyuho.staygate.contracts.doorlock.CredentialCommand
import com.yuhoyuho.staygate.contracts.doorlock.CredentialEntry
import com.yuhoyuho.staygate.contracts.doorlock.CredentialState
import com.yuhoyuho.staygate.contracts.doorlock.DoorlockApiPaths
import com.yuhoyuho.staygate.doorlocksim.fault.DelayedApplies
import com.yuhoyuho.staygate.doorlocksim.fault.DoorlockFault
import com.yuhoyuho.staygate.doorlocksim.fault.DoorlockFaultInjector
import jakarta.servlet.http.HttpServletRequest
import org.springframework.beans.factory.annotation.Value
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.stereotype.Component
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.json.JsonMapper
import java.time.Clock
import java.time.Instant
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

data class DoorlockStats(
    val applied: Long,
    val replayed: Long,
    val stale: Long,
    val duplicateApplies: Long,
    /** 같은 권한이 REVOKED였다가 ACTIVE로 적용된 횟수. 0이 아니면 "되살아난 권한"이다 (ADR 0013-5). */
    val resurrections: Long,
    val active: Int,
)

/**
 * 도어락 게이트웨이의 권한 상태 (ADR 0013-4). 권한마다 원자적으로 판정한다 (`ConcurrentHashMap.compute`).
 * 1. 같은 commandId가 저장돼 있으면 저장된 응답을 `replayed=true`로 돌려준다
 * 2. `version <= lastAppliedVersion` → STALE (회수 묘비도 버전을 가진다 → 늦게 온 v1은 STALE)
 * 3. 아니면 적용한다. REVOKED → ACTIVE 적용은 되살아난 권한으로 센다
 */
@Component
class CredentialStore {
    private val credentials = ConcurrentHashMap<String, CredentialEntry>()
    private val results: MutableMap<String, CredentialApplyResponse> = Collections.synchronizedMap(
        object : LinkedHashMap<String, CredentialApplyResponse>(1024, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CredentialApplyResponse>) = size > COMMAND_CAPACITY
        },
    )
    private val appliedVersions = ConcurrentHashMap.newKeySet<String>()
    private val applied = AtomicLong()
    private val replayed = AtomicLong()
    private val stale = AtomicLong()
    private val duplicateApplies = AtomicLong()
    private val resurrections = AtomicLong()

    fun apply(credentialId: String, command: CredentialCommand): CredentialApplyResponse {
        lateinit var response: CredentialApplyResponse
        credentials.compute(credentialId) { _, current ->
            val stored = results[command.commandId]
            val currentVersion = current?.appliedVersion ?: -1
            when {
                stored != null -> {
                    response = stored.copy(replayed = true)
                    replayed.incrementAndGet()
                    current
                }
                command.version <= currentVersion -> {
                    response = CredentialApplyResponse(CredentialApplyResult.STALE, currentVersion)
                    results[command.commandId] = response
                    stale.incrementAndGet()
                    current
                }
                else -> {
                    if (!appliedVersions.add("$credentialId@${command.version}")) duplicateApplies.incrementAndGet()
                    if (current?.state == CredentialState.REVOKED && command.state == CredentialState.ACTIVE) resurrections.incrementAndGet()
                    response = CredentialApplyResponse(CredentialApplyResult.APPLIED, command.version)
                    results[command.commandId] = response
                    applied.incrementAndGet()
                    CredentialEntry(credentialId, command.deviceId, command.state, command.version, command.validFrom, command.validUntil)
                }
            }
        }
        return response
    }

    fun find(credentialId: String): CredentialEntry? = credentials[credentialId]

    fun all(): List<CredentialEntry> = credentials.values.sortedBy { it.credentialId }

    fun stats() = DoorlockStats(
        applied.get(), replayed.get(), stale.get(), duplicateApplies.get(), resurrections.get(),
        credentials.values.count { it.state == CredentialState.ACTIVE },
    )

    /** 도어락 재시작 흉내: 권한·묘비·저장된 응답·통계를 모두 잃는다. */
    fun reset() {
        credentials.clear()
        results.clear()
        appliedVersions.clear()
        listOf(applied, replayed, stale, duplicateApplies, resurrections).forEach { it.set(0) }
    }

    private companion object {
        const val COMMAND_CAPACITY = 200_000
    }
}

data class AccessRequest(val credentialId: String, val at: String)

enum class AccessReason { GRANTED, UNKNOWN, WRONG_DEVICE, REVOKED, OUTSIDE_WINDOW }

data class AccessResponse(val granted: Boolean, val reason: AccessReason)

/**
 * core → 도어락 수신 계약 (contracts DoorlockContracts). 명령은 HMAC 서명을 검사한다 (서명 시각은 벽시계 기준, 허용 300초).
 * 응답: 200 APPLIED·STALE / 401 서명 / 400 본문 / 500·504·503 장애 주입.
 */
@RestController
class DoorlockGatewayController(
    private val store: CredentialStore,
    private val faults: DoorlockFaultInjector,
    private val delayed: DelayedApplies,
    private val json: JsonMapper,
    @Value("\${doorlocksim.secret}") private val secret: String,
) {
    private val clock: Clock = Clock.systemUTC()

    @PutMapping("${DoorlockApiPaths.CREDENTIALS}/{credentialId}")
    fun put(
        @PathVariable credentialId: String,
        @RequestBody body: String,
        @RequestHeader(DoorlockApiPaths.SIGNATURE_HEADER, required = false) signature: String?,
        request: HttpServletRequest,
    ): ResponseEntity<CredentialApplyResponse> {
        val verification = ChannelSignature.verify(secret, signature, request.method, request.requestURI, body, clock.instant().epochSecond)
        if (verification != ChannelSignature.Verification.VALID) throw ResponseStatusException(HttpStatus.UNAUTHORIZED, "서명 검증 실패: $verification")
        val command = parse(body)
        val settings = faults.settings
        if (settings.outage) return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build()
        if (settings.latencyMs > 0) Thread.sleep(settings.latencyMs)
        return when (faults.decide()) {
            DoorlockFault.NONE -> ResponseEntity.ok(store.apply(credentialId, command))
            DoorlockFault.FAIL -> ResponseEntity.internalServerError().build()
            DoorlockFault.TIMEOUT -> {
                Thread.sleep(settings.timeoutDelayMs)
                ResponseEntity.status(HttpStatus.GATEWAY_TIMEOUT).build()
            }
            DoorlockFault.RESPONSE_LOSS -> {
                val response = store.apply(credentialId, command)
                Thread.sleep(settings.lossDelayMs)
                ResponseEntity.ok(response)
            }
            // 지금은 실패로 응답하고, 같은 명령이 나중에 도착한다 (네트워크에서 늦게 온 오래된 명령)
            DoorlockFault.DELAYED_APPLY -> {
                delayed.later(settings.applyDelayMs) { store.apply(credentialId, command) }
                ResponseEntity.internalServerError().build()
            }
        }
    }

    /** 대사용 스냅샷 (묘비 포함). 실제 장비처럼 전면 장애·실패·타임아웃을 받는다. 검사기는 장애 없는 `/admin/credentials`를 쓴다. */
    @GetMapping(DoorlockApiPaths.CREDENTIALS)
    fun snapshot(): ResponseEntity<List<CredentialEntry>> {
        val settings = faults.settings
        if (settings.outage) return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build()
        return when (faults.decideRead()) {
            DoorlockFault.FAIL -> ResponseEntity.internalServerError().build()
            DoorlockFault.TIMEOUT -> {
                Thread.sleep(settings.timeoutDelayMs)
                ResponseEntity.status(HttpStatus.GATEWAY_TIMEOUT).build()
            }
            else -> ResponseEntity.ok(store.all())
        }
    }

    /** 출입 판정 (PLAN 5.5): ACTIVE + 같은 도어락 + `validFrom <= at < validUntil`. 장애 주입을 받지 않는다 (판정 규칙 검증용). */
    @PostMapping("/doorlock/devices/{deviceId}/access")
    fun access(@PathVariable deviceId: String, @RequestBody request: AccessRequest): AccessResponse {
        val at = instant(request.at, "at")
        val entry = store.find(request.credentialId) ?: return AccessResponse(false, AccessReason.UNKNOWN)
        val reason = when {
            entry.deviceId != deviceId -> AccessReason.WRONG_DEVICE
            entry.state != CredentialState.ACTIVE -> AccessReason.REVOKED
            at < Instant.parse(entry.validFrom) || at >= Instant.parse(entry.validUntil) -> AccessReason.OUTSIDE_WINDOW
            else -> AccessReason.GRANTED
        }
        return AccessResponse(reason == AccessReason.GRANTED, reason)
    }

    private fun parse(body: String): CredentialCommand {
        val command = try {
            json.readValue(body, CredentialCommand::class.java)
        } catch (e: Exception) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "본문을 읽을 수 없습니다")
        }
        require(command.commandId.isNotBlank() && command.deviceId.isNotBlank(), "commandId·deviceId가 필요합니다")
        require(command.version >= 0, "version은 0 이상이어야 합니다")
        val validFrom = instant(command.validFrom, "validFrom")
        val validUntil = instant(command.validUntil, "validUntil")
        require(validFrom < validUntil, "validFrom은 validUntil보다 앞서야 합니다")
        return command
    }

    private fun instant(value: String, field: String): Instant =
        runCatching { Instant.parse(value) }.getOrElse { throw ResponseStatusException(HttpStatus.BAD_REQUEST, "$field 는 ISO-8601 시각이어야 합니다") }

    private fun require(condition: Boolean, message: String) {
        if (!condition) throw ResponseStatusException(HttpStatus.BAD_REQUEST, message)
    }
}
