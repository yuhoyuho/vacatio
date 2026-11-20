package com.yuhoyuho.staygate.channelsim.fault

import com.yuhoyuho.staygate.contracts.channel.Channels
import io.micrometer.core.instrument.MeterRegistry
import org.springframework.stereotype.Component
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random

/**
 * 채널별 장애 설정 (구현 명세 5.2). 확률은 수신 요청 하나마다 한 번 뽑아 순서대로 판정한다:
 * failure → timeout → responseLoss → delayedApply → reject(400 계약 오류). 합이 1을 넘으면 거절한다.
 * 아웃바운드(채널 → core) 항목(duplicate·replayOld·confirmResponseLoss)은 예약 클라이언트(U6)가 쓴다.
 */
data class FaultSettings(
    val failureRate: Double = 0.0,
    val timeoutRate: Double = 0.0,
    val timeoutDelayMs: Long = 3_000,
    val responseLossRate: Double = 0.0,
    val lossDelayMs: Long = 3_000,
    val delayedApplyRate: Double = 0.0,
    val rejectRate: Double = 0.0,
    val applyDelayMs: Long = 1_500,
    val latencyMs: Long = 0,
    val duplicateRate: Double = 0.0,
    val replayOldRate: Double = 0.0,
    val confirmResponseLossRate: Double = 0.0,
    // 모델 B 웹훅 (채널 → core, ADR 0012): 지연(노출 재고가 늦게 갱신되는 효과), 같은 eventId 중복, 취소 v2를 생성 v1보다 먼저, 첫 응답 유실 후 재전송
    val webhookDelayMs: Long = 0,
    val webhookDuplicateRate: Double = 0.0,
    val webhookReorderRate: Double = 0.0,
    val webhookLossRate: Double = 0.0,
) {
    fun validationError(): String? {
        val rates = listOf(
            failureRate, timeoutRate, responseLossRate, delayedApplyRate, rejectRate, duplicateRate, replayOldRate, confirmResponseLossRate,
            webhookDuplicateRate, webhookReorderRate, webhookLossRate,
        )
        val delays = listOf(timeoutDelayMs, lossDelayMs, applyDelayMs, latencyMs, webhookDelayMs)
        return when {
            rates.any { it !in 0.0..1.0 } -> "확률은 0~1이어야 합니다"
            failureRate + timeoutRate + responseLossRate + delayedApplyRate + rejectRate > 1.0 + 1e-9 -> "수신 장애 확률의 합이 1을 넘습니다"
            delays.any { it < 0 } -> "지연은 0 이상이어야 합니다"
            else -> null
        }
    }

    companion object {
        val NONE = FaultSettings()
    }
}

enum class Fault { NONE, FAIL, TIMEOUT, RESPONSE_LOSS, DELAYED_APPLY, REJECT }

@Component
class FaultInjector(private val meterRegistry: MeterRegistry) {

    private val settings = ConcurrentHashMap<String, FaultSettings>()
    private val randoms = ConcurrentHashMap<String, Random>()
    private val counts = ConcurrentHashMap<String, ConcurrentHashMap<Fault, AtomicLong>>()

    @Volatile
    private var seed: Long = System.nanoTime()

    // 지연 적용 작업. 데몬 스레드라 앱 종료를 막지 않는다
    private val delayed = Executors.newScheduledThreadPool(4) { r -> Thread(r, "channelsim-delayed-apply").apply { isDaemon = true } }

    fun settings(channel: String): FaultSettings = settings[channel] ?: FaultSettings.NONE

    fun all(): Map<String, FaultSettings> = Channels.ALL.associateWith(::settings)

    /** [channel]이 "*"이면 전체 채널. */
    fun set(channel: String, value: FaultSettings) {
        (if (channel == ALL) Channels.ALL else listOf(channel)).forEach { settings[it] = value }
    }

    fun clear() = settings.clear()

    /** 난수를 채널마다 `Random(seed + 채널 index)`로 다시 만든다 → 같은 설정에서 같은 장애 순서가 재현된다. */
    fun reseed(value: Long) {
        seed = value
        randoms.clear()
    }

    fun resetCounts() = counts.clear()

    fun counts(channel: String): Map<Fault, Long> =
        counts[channel].orEmpty().filterKeys { it != Fault.NONE }.mapValues { it.value.get() }

    /** 수신 요청 하나의 장애 판정. */
    fun decide(channel: String): Fault {
        val s = settings(channel)
        val roll = next(channel)
        var threshold = 0.0
        val fault = listOf(
            Fault.FAIL to s.failureRate,
            Fault.TIMEOUT to s.timeoutRate,
            Fault.RESPONSE_LOSS to s.responseLossRate,
            Fault.DELAYED_APPLY to s.delayedApplyRate,
            Fault.REJECT to s.rejectRate,
        ).firstOrNull { (_, rate) -> threshold += rate; roll < threshold }?.first ?: Fault.NONE
        record(channel, fault)
        return fault
    }

    /** 아웃바운드 장애(예약 클라이언트)용 확률 판정. */
    fun roll(channel: String, rate: Double): Boolean = rate > 0 && next(channel) < rate

    fun later(delayMs: Long, task: () -> Unit) {
        delayed.schedule(task, delayMs, TimeUnit.MILLISECONDS)
    }

    private fun next(channel: String): Double {
        val random = randoms.computeIfAbsent(channel) { Random(seed + Channels.ALL.indexOf(it)) }
        return synchronized(random) { random.nextDouble() }
    }

    private fun record(channel: String, fault: Fault) {
        counts.computeIfAbsent(channel) { ConcurrentHashMap() }.computeIfAbsent(fault) { AtomicLong() }.incrementAndGet()
        if (fault != Fault.NONE) meterRegistry.counter("channelsim.faults", "channel", channel, "kind", fault.name).increment()
    }

    companion object {
        const val ALL = "*"
    }
}
