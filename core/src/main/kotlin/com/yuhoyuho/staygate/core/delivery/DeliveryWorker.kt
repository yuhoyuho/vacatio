package com.yuhoyuho.staygate.core.delivery

import com.yuhoyuho.staygate.contracts.CommandIds
import com.yuhoyuho.staygate.contracts.channel.ApplyResult
import com.yuhoyuho.staygate.contracts.channel.InventoryCommand
import com.yuhoyuho.staygate.contracts.channel.ReservationStatusCommand
import com.yuhoyuho.staygate.core.channel.ChannelPort
import com.yuhoyuho.staygate.core.channel.ChannelProperties
import com.yuhoyuho.staygate.core.channel.FailureKind
import com.yuhoyuho.staygate.core.channel.SendResult
import com.yuhoyuho.staygate.core.common.time.nowMillis
import com.yuhoyuho.staygate.core.outbox.DeliveryStore
import com.yuhoyuho.staygate.core.outbox.OutboxDelivery
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Timer
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.DisposableBean
import org.springframework.beans.factory.annotation.Value
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/** 전달 재시도 간격: `min(cap, base × 2^(attempts−1))` 범위의 full jitter (ADR 0008-7). */
@Component
class DeliveryBackoff(
    @Value("\${staygate.delivery.base-backoff:1s}") private val base: Duration,
    @Value("\${staygate.delivery.max-backoff:30s}") private val cap: Duration,
) {
    private val random = Random.Default

    fun delay(attempts: Int): Duration {
        val ceiling = base.multipliedBy(1L shl (attempts - 1).coerceIn(0, 20)).coerceAtMost(cap)
        return Duration.ofMillis(random.nextLong(ceiling.toMillis() + 1))
    }
}

/**
 * 전달 워커 (구현 명세 4.2). 채널마다 전용 실행기를 둔다: 한 채널이 타임아웃으로 묶여도 다른 채널 스레드는 그대로 돈다.
 * - 스케줄러는 채널마다 [runOnce]를 그 채널의 드라이버 스레드에 넘기기만 한다 (이미 돌고 있으면 건너뜀)
 * - [runOnce]는 작업을 잡아 그 채널의 송신 풀에서 병렬로 보내고, 끝날 때까지 기다린다
 * - 보내기 직전에 최신 상태를 읽어 그 버전으로 commandId를 만든다. 대상이 이미 반영한 버전이면 보내지 않는다 (SUPERSEDED)
 * 테스트는 스케줄러를 끄고 [runOnce]를 직접 부른다.
 */
@Component
class DeliveryWorker(
    private val store: DeliveryStore,
    private val reader: DeliveryStateReader,
    private val port: ChannelPort,
    private val channels: ChannelProperties,
    private val backoff: DeliveryBackoff,
    private val meterRegistry: MeterRegistry,
    private val clock: Clock,
    @Value("\${staygate.delivery.lease:30s}") private val lease: Duration,
    @Value("\${staygate.delivery.batch-size:50}") private val batchSize: Int,
    @Value("\${staygate.delivery.max-attempts:10}") private val maxAttempts: Int,
    @Value("\${staygate.delivery.threads-per-channel:4}") private val threadsPerChannel: Int,
) : DisposableBean {

    private val drivers = ConcurrentHashMap<String, ExecutorService>()
    private val senders = ConcurrentHashMap<String, ExecutorService>()
    private val running = ConcurrentHashMap<String, AtomicBoolean>()
    private val propagation = ConcurrentHashMap<String, Timer>()
    private val stages = ConcurrentHashMap<String, Timer>()

    @Scheduled(fixedDelayString = "\${staygate.delivery.interval:100ms}")
    fun scheduled() = dispatchAll()

    /** 채널마다 runOnce를 그 채널의 드라이버 스레드에 넘긴다. 이미 돌고 있는 채널은 건너뛴다. */
    fun dispatchAll() {
        channels.names.forEach { channel ->
            val flag = running.computeIfAbsent(channel) { AtomicBoolean() }
            if (!flag.compareAndSet(false, true)) return@forEach
            try {
                driver(channel).execute { drain(channel, flag) }
            } catch (e: RejectedExecutionException) {
                // 종료 중(shutdownNow 뒤)에 스케줄이 한 번 더 돌면 거절된다. 깃발을 되돌려야 awaitIdle이 막히지 않는다
                flag.set(false)
            }
        }
    }

    private fun drain(channel: String, flag: AtomicBoolean) {
        try {
            // 배치가 가득 차 있으면 남은 작업이 있다는 뜻이다 → 다음 주기를 기다리지 않고 이어서 처리한다 (상한 있음)
            var rounds = 0
            while (runOnce(channel) >= batchSize && ++rounds < MAX_ROUNDS_PER_TICK) Unit
        } catch (e: Exception) {
            log.error("전달 실행 실패 channel={}", channel, e)
        } finally {
            flag.set(false)
        }
    }

    /** [destination]의 보낼 작업을 잡아 보낸다. 처리한 작업 수. */
    fun runOnce(destination: String): Int {
        val started = System.nanoTime()
        val claimedAt = clock.nowMillis()
        val jobs = timed(stage("staygate.delivery.claim", destination)) { store.claim(destination, claimedAt, lease, batchSize) }
        if (jobs.isEmpty()) return 0
        // 단계별 지연 (Phase 3 U0): 반영 대기 시작(pendingSince) → 워커가 가져감. 디스패치 지연을 포함한다
        jobs.forEach { job -> job.pendingSince?.let { stage("staygate.delivery.claim.delay", destination).record(Duration.between(it, claimedAt).coerceAtLeast(Duration.ZERO)) } }
        try {
            return sendAll(destination, jobs)
        } finally {
            stage("staygate.delivery.batch", destination).record(System.nanoTime() - started, TimeUnit.NANOSECONDS)
        }
    }

    private fun sendAll(destination: String, jobs: List<OutboxDelivery>): Int {
        // 보낼 상태는 배치 단위로 한 번에 읽는다 (리소스 종류마다 쿼리 1번)
        val readAt = clock.nowMillis()
        val latest = timed(stage("staygate.delivery.read", destination)) { reader.latestAll(jobs) }
        val pool = sender(destination)
        jobs.map { job -> job to pool.submit { process(job, latest[job.deliveryJobId], readAt) } }.forEach { (job, future) ->
            try {
                future.get()
            } catch (e: Exception) {
                // 작업은 IN_FLIGHT로 남고 lease가 끝나면 다시 가져간다
                count(destination, "error")
                log.error("전달 처리 중 오류 deliveryJobId={}", job.deliveryJobId, e)
            }
        }
        return jobs.size
    }

    /** 모든 채널의 진행 중 실행이 끝날 때까지 기다린다 (테스트·종료용). */
    fun awaitIdle(timeout: Duration) {
        val deadline = System.nanoTime() + timeout.toNanos()
        while (running.values.any { it.get() }) {
            check(System.nanoTime() < deadline) { "전달 실행이 $timeout 안에 끝나지 않았습니다" }
            Thread.sleep(20)
        }
    }

    private fun process(job: OutboxDelivery, latest: LatestState?, readAt: Instant) {
        if (latest == null) {
            log.warn("리소스가 없어 보낼 상태가 없습니다 deliveryJobId={} {} {}", job.deliveryJobId, job.resourceType, job.resourceKey)
            finish(job, job.targetVersion, job.lastCommandId, "missing")
            return
        }
        if (latest.version <= job.sentVersion) {
            finish(job, job.sentVersion, job.lastCommandId, "superseded")
            return
        }
        val commandId = CommandIds.of(job.destination, job.resourceType, job.resourceKey, latest.version)
        val result = timed(stage("staygate.delivery.send", job.destination)) { send(job.destination, latest, commandId) }
        when (result) {
            is SendResult.Acknowledged -> {
                val outcome = when {
                    result.response.result == ApplyResult.STALE -> "stale"
                    result.response.replayed -> "replayed"
                    else -> "applied"
                }
                finish(job, result.response.appliedVersion, commandId, outcome, readAt)
            }
            is SendResult.Failed -> {
                val now = clock.nowMillis()
                val attempts = job.attempts + 1
                val dlq = !result.kind.retryable || attempts >= maxAttempts
                val next = if (dlq) now else now.plus(backoff.delay(attempts))
                val recorded = timed(stage("staygate.delivery.store", job.destination, "fail")) { store.fail(job, commandId, result.detail, now, next, dlq) }
                if (!recorded) count(job.destination, "lease_lost")
                count(job.destination, if (dlq) "dlq" else if (result.kind == FailureKind.TIMEOUT) "timeout" else "failed")
                if (dlq) log.warn("전달 DLQ deliveryJobId={} {} {} attempts={} {}", job.deliveryJobId, job.destination, job.resourceKey, attempts, result.detail)
            }
        }
    }

    private fun send(destination: String, latest: LatestState, commandId: String): SendResult = when (latest) {
        is LatestState.Inventory -> port.sendInventory(
            destination, latest.roomTypeId, latest.date, InventoryCommand(commandId, latest.available, latest.version),
        )
        is LatestState.Reservation -> latest.externalReservationId
            ?.let { port.sendReservation(destination, latest.reservationId, ReservationStatusCommand(commandId, it, latest.status, latest.version)) }
            ?: SendResult.Failed(FailureKind.CONTRACT_ERROR, "외부 예약 번호가 없는 예약은 채널에 보낼 수 없습니다")
    }

    private fun finish(job: OutboxDelivery, confirmedVersion: Long, commandId: String?, outcome: String, readAt: Instant? = null) {
        val now = clock.nowMillis()
        val before = timed(stage("staygate.delivery.store", job.destination, "complete")) { store.complete(job, confirmedVersion, commandId, now, readAt ?: now) }
        if (before == null) {
            count(job.destination, "lease_lost")
            return
        }
        before.pendingSince?.let { since -> record(job.destination, since, now) }
        count(job.destination, outcome)
    }

    private fun record(destination: String, since: Instant, now: Instant) {
        val timer = propagation.computeIfAbsent(destination) {
            Timer.builder("staygate.delivery.propagation").tag("destination", it).publishPercentileHistogram().register(meterRegistry)
        }
        timer.record(Duration.between(since, now).coerceAtLeast(Duration.ZERO))
    }

    /** 단계별 지연 타이머 (Phase 3 U0). p95를 실험 스크립트가 버킷으로 계산하므로 히스토그램을 노출한다. */
    private fun stage(name: String, destination: String, op: String? = null): Timer = stages.computeIfAbsent("$name|$destination|$op") {
        Timer.builder(name).tag("destination", destination).apply { op?.let { tag("op", it) } }.publishPercentileHistogram().register(meterRegistry)
    }

    private inline fun <T> timed(timer: Timer, block: () -> T): T {
        val started = System.nanoTime()
        try {
            return block()
        } finally {
            timer.record(System.nanoTime() - started, TimeUnit.NANOSECONDS)
        }
    }

    private fun count(destination: String, outcome: String) =
        meterRegistry.counter("staygate.delivery.attempts", "destination", destination, "outcome", outcome).increment()

    private fun driver(channel: String) = drivers.computeIfAbsent(channel) { ch ->
        Executors.newSingleThreadExecutor { r -> Thread(r, "delivery-$ch").apply { isDaemon = true } }
    }

    private fun sender(channel: String) = senders.computeIfAbsent(channel) { ch ->
        val n = AtomicInteger()
        Executors.newFixedThreadPool(threadsPerChannel) { r -> Thread(r, "delivery-$ch-${n.incrementAndGet()}").apply { isDaemon = true } }
    }

    override fun destroy() {
        (drivers.values + senders.values).forEach { it.shutdownNow() }
    }

    private companion object {
        val log = LoggerFactory.getLogger(DeliveryWorker::class.java)
        const val MAX_ROUNDS_PER_TICK = 50
    }
}
