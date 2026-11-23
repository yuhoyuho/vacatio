package com.yuhoyuho.staygate.doorlocksim.admin

import com.yuhoyuho.staygate.contracts.doorlock.CredentialEntry
import com.yuhoyuho.staygate.doorlocksim.fault.DelayedApplies
import com.yuhoyuho.staygate.doorlocksim.fault.DoorlockFaultInjector
import com.yuhoyuho.staygate.doorlocksim.fault.DoorlockFaultSettings
import com.yuhoyuho.staygate.doorlocksim.gateway.CredentialStore
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ResponseStatusException

/** 수신 통계 + 장애 횟수 + 아직 도착하지 않은 지연 명령 수. */
data class DoorlockReport(
    val applied: Long,
    val replayed: Long,
    val stale: Long,
    val duplicateApplies: Long,
    val resurrections: Long,
    val active: Int,
    val pendingDelayed: Int,
    val faults: Map<String, Long>,
)

data class SeedRequest(val seed: Long)

data class FlushResult(val ran: Int)

/** 실험·테스트용 관리 API (PLAN 4절 `/admin/faults`와 같은 방식). */
@RestController
class DoorlockAdminController(
    private val store: CredentialStore,
    private val faults: DoorlockFaultInjector,
    private val delayed: DelayedApplies,
) {

    @GetMapping("/admin/stats")
    fun stats(): DoorlockReport {
        val s = store.stats()
        return DoorlockReport(s.applied, s.replayed, s.stale, s.duplicateApplies, s.resurrections, s.active, delayed.pending(), faults.counts())
    }

    /** 장애 없이 읽는 실제 권한 상태 (묘비 포함). 독립 검사기의 도어락 판정용. */
    @GetMapping("/admin/credentials")
    fun credentials(): List<CredentialEntry> = store.all()

    /** 도어락 재시작과 같은 효과: 권한·묘비·지연 명령·통계를 모두 잃는다. 장애 설정은 그대로 둔다. */
    @PostMapping("/admin/reset")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun reset() {
        store.reset()
        delayed.clear()
        faults.resetCounts()
    }

    @GetMapping("/admin/faults")
    fun faults(): DoorlockFaultSettings = faults.settings

    @PutMapping("/admin/faults")
    fun setFaults(@RequestBody settings: DoorlockFaultSettings): DoorlockFaultSettings {
        settings.validationError()?.let { throw ResponseStatusException(HttpStatus.BAD_REQUEST, it) }
        faults.set(settings)
        return settings
    }

    @DeleteMapping("/admin/faults")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun clearFaults() = faults.clear()

    @PutMapping("/admin/faults/seed")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun seed(@RequestBody request: SeedRequest) = faults.reseed(request.seed)

    /** 지연 적용 대기 명령을 지금 도착시킨다 (테스트가 순서 역전을 결정적으로 만든다). */
    @PostMapping("/admin/delayed/flush")
    fun flush(): FlushResult = FlushResult(delayed.flush())
}
