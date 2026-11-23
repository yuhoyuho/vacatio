package com.yuhoyuho.staygate.doorlocksim.fault

import io.micrometer.core.instrument.MeterRegistry
import org.springframework.stereotype.Component
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random

/**
 * 도어락 장애 설정 (PLAN 6절 Phase 4: 실패 30% + 타임아웃 5%, 100% 장애 10분). 확률은 명령 하나마다 한 번 뽑아 순서대로 판정한다:
 * failure → timeout → responseLoss → delayedApply. 합이 1을 넘으면 거절한다. [outage]는 확률과 상관없이 명령·조회 전부 503이다.
 */
data class DoorlockFaultSettings(
    val failureRate: Double = 0.0,
    val timeoutRate: Double = 0.0,
    val timeoutDelayMs: Long = 3_000,
    val responseLossRate: Double = 0.0,
    val lossDelayMs: Long = 3_000,
    val delayedApplyRate: Double = 0.0,
    val applyDelayMs: Long = 1_500,
    val latencyMs: Long = 0,
    val outage: Boolean = false,
) {
    fun validationError(): String? {
        val rates = listOf(failureRate, timeoutRate, responseLossRate, delayedApplyRate)
        return when {
            rates.any { it !in 0.0..1.0 } -> "확률은 0~1이어야 합니다"
            rates.sum() > 1.0 + 1e-9 -> "장애 확률의 합이 1을 넘습니다"
            listOf(timeoutDelayMs, lossDelayMs, applyDelayMs, latencyMs).any { it < 0 } -> "지연은 0 이상이어야 합니다"
            else -> null
        }
    }

    companion object {
        val NONE = DoorlockFaultSettings()
    }
}

enum class DoorlockFault { NONE, FAIL, TIMEOUT, RESPONSE_LOSS, DELAYED_APPLY }

@Component
class DoorlockFaultInjector(private val meterRegistry: MeterRegistry) {

    // @Component는 all-open이라 private set을 쓸 수 없다 → 읽기 전용 속성 + 내부 필드
    @Volatile
    private var current: DoorlockFaultSettings = DoorlockFaultSettings.NONE

    val settings: DoorlockFaultSettings get() = current

    @Volatile
    private var random = Random(System.nanoTime())
    private val counts = ConcurrentHashMap<DoorlockFault, AtomicLong>()

    fun set(value: DoorlockFaultSettings) {
        current = value
    }

    fun clear() {
        current = DoorlockFaultSettings.NONE
    }

    /** 같은 시드면 같은 장애 순서가 재현된다. */
    fun reseed(seed: Long) {
        random = Random(seed)
        readRandom = Random(seed + 1)
    }

    fun resetCounts() = counts.clear()

    fun counts(): Map<String, Long> = counts.filterKeys { it != DoorlockFault.NONE }.mapKeys { it.key.name }.mapValues { it.value.get() }

    /** 명령 하나의 장애 판정. */
    fun decide(): DoorlockFault = decideAmong(
        listOf(
            DoorlockFault.FAIL to settings.failureRate,
            DoorlockFault.TIMEOUT to settings.timeoutRate,
            DoorlockFault.RESPONSE_LOSS to settings.responseLossRate,
            DoorlockFault.DELAYED_APPLY to settings.delayedApplyRate,
        ),
    )

    /**
     * 조회(대사용 스냅샷)의 장애 판정: 실패·타임아웃만 의미가 있다. 명령과 같은 난수를 쓰지 않아 고정 시드의 명령 장애 순서가
     * 조회 횟수에 따라 어긋나지 않고, 적용하지 않는 장애(응답 유실·지연 적용)가 집계에 섞이지 않는다 (코드 리뷰).
     */
    fun decideRead(): DoorlockFault {
        val s = settings
        val roll = readRandom.let { synchronized(it) { it.nextDouble() } }
        val fault = when {
            roll < s.failureRate -> DoorlockFault.FAIL
            roll < s.failureRate + s.timeoutRate -> DoorlockFault.TIMEOUT
            else -> DoorlockFault.NONE
        }
        record(fault)
        return fault
    }

    @Volatile
    private var readRandom = Random(System.nanoTime() + 1)

    private fun decideAmong(candidates: List<Pair<DoorlockFault, Double>>): DoorlockFault {
        val roll = random.let { synchronized(it) { it.nextDouble() } }
        var threshold = 0.0
        val fault = candidates.firstOrNull { (_, rate) -> threshold += rate; roll < threshold }?.first ?: DoorlockFault.NONE
        record(fault)
        return fault
    }

    private fun record(fault: DoorlockFault) {
        counts.computeIfAbsent(fault) { AtomicLong() }.incrementAndGet()
        if (fault != DoorlockFault.NONE) meterRegistry.counter("doorlocksim.faults", "kind", fault.name).increment()
    }
}

/**
 * 지연 적용(늦게 도착한 오래된 명령) 대기열. 기본은 [DoorlockFaultSettings.applyDelayMs] 뒤 실행이고,
 * `/admin/delayed/flush`가 남은 것을 지금 실행한다 (테스트가 도착 순서를 결정적으로 만든다). 각 작업은 한 번만 실행된다.
 */
@Component
class DelayedApplies {
    private class Pending(val task: () -> Unit) {
        val done = AtomicBoolean()

        fun runOnce() {
            if (done.compareAndSet(false, true)) task()
        }
    }

    private val queue = ConcurrentLinkedQueue<Pending>()
    private val scheduler = Executors.newScheduledThreadPool(2) { r -> Thread(r, "doorlocksim-delayed-apply").apply { isDaemon = true } }

    fun later(delayMs: Long, task: () -> Unit) {
        val pending = Pending(task)
        queue += pending
        scheduler.schedule({ pending.runOnce(); queue.remove(pending) }, delayMs, TimeUnit.MILLISECONDS)
    }

    /** 남은 지연 작업을 지금 실행한다. 실행한 수. */
    fun flush(): Int {
        var ran = 0
        while (true) {
            val next = queue.poll() ?: return ran
            if (!next.done.get()) {
                next.runOnce()
                ran++
            }
        }
    }

    fun pending(): Int = queue.count { !it.done.get() }

    /** 재시작 흉내: 아직 도착하지 않은 명령도 함께 사라진다. */
    fun clear() {
        queue.forEach { it.done.set(true) }
        queue.clear()
    }
}
