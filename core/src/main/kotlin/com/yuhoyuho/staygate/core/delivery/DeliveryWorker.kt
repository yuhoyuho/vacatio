package com.yuhoyuho.staygate.core.delivery

import com.yuhoyuho.staygate.contracts.CommandIds
import com.yuhoyuho.staygate.contracts.channel.ApplyResult
import com.yuhoyuho.staygate.contracts.channel.InventoryCommand
import com.yuhoyuho.staygate.contracts.channel.ReservationStatusCommand
import com.yuhoyuho.staygate.contracts.channel.ResourceType
import com.yuhoyuho.staygate.contracts.doorlock.CredentialCommand
import com.yuhoyuho.staygate.core.doorlock.CredentialConfirmations
import com.yuhoyuho.staygate.core.doorlock.DoorlockPort
import com.yuhoyuho.staygate.core.doorlock.DoorlockProperties
import com.yuhoyuho.staygate.core.channel.ChannelPort
import com.yuhoyuho.staygate.core.channel.ChannelProperties
import com.yuhoyuho.staygate.core.channel.FailureKind
import com.yuhoyuho.staygate.core.channel.SendResult
import com.yuhoyuho.staygate.core.common.time.nowMillis
import com.yuhoyuho.staygate.core.outbox.Confirmed
import com.yuhoyuho.staygate.core.outbox.DeliveryOutcome
import com.yuhoyuho.staygate.core.outbox.DeliveryStore
import com.yuhoyuho.staygate.core.outbox.Failed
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
    private val destinations: DeliveryDestinations,
    private val doorlockPort: DoorlockPort,
    private val doorlock: DoorlockProperties,
    private val confirmations: CredentialConfirmations,
    @Value("\${staygate.delivery.lease:30s}") private val lease: Duration,
    @Value("\${staygate.delivery.batch-size:64}") private val batchSize: Int,
    @Value("\${staygate.delivery.max-attempts:10}") private val maxAttempts: Int,
    @Value("\${staygate.delivery.threads-per-channel:16}") private val threadsPerChannel: Int,
) : DisposableBean {

    init {
        // ADR 0010-3: 배치 하나를 끝내기 전에 lease가 끝나면 다른 워커가 같은 작업을 다시 잡는다.
        // 최악의 배치 시간 = ⌈배치 / 송신 스레드⌉ × (연결 + 읽기 타임아웃). 여유를 두고 2배 이상이어야 한다
        val waves = (batchSize + threadsPerChannel - 1) / threadsPerChannel
        // 도어락도 같은 워커로 보낸다 (ADR 0013-8) → 두 대상 중 느린 쪽 타임아웃으로 판정한다
        val perRequest = maxOf(channels.connectTimeout.plus(channels.readTimeout), doorlock.connectTimeout.plus(doorlock.readTimeout))
        val worstBatch = perRequest.multipliedBy(waves.toLong())
        require(lease >= worstBatch.multipliedBy(2)) {
            "staygate.delivery.lease($lease)는 배치 최악 처리 시간($worstBatch = ⌈$batchSize/$threadsPerChannel⌉ × $perRequest " +
                "(채널·도어락 중 큰 연결 + 읽기 타임아웃))의 2배 이상이어야 합니다"
        }
    }

    private val drivers = ConcurrentHashMap<String, ExecutorService>()
    private val senders = ConcurrentHashMap<String, ExecutorService>()
    private val running = ConcurrentHashMap<String, AtomicBoolean>()
    private val propagation = ConcurrentHashMap<String, Timer>()
    private val stages = ConcurrentHashMap<String, Timer>()

    @Scheduled(fixedDelayString = "\${staygate.delivery.interval:100ms}")
    fun scheduled() = dispatchAll()

    /** 채널마다 runOnce를 그 채널의 드라이버 스레드에 넘긴다. 이미 돌고 있는 채널은 건너뛴다. */
    fun dispatchAll() {
        destinations.names.forEach { channel ->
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
        val results = jobs.map { job -> job to pool.submit<Result> { process(job, latest[job.deliveryJobId], readAt) } }.mapNotNull { (job, future) ->
            try {
                future.get()
            } catch (e: Exception) {
                // 작업은 IN_FLIGHT로 남고 lease가 끝나면 다시 가져간다
                count(destination, "error")
                log.error("전달 처리 중 오류 deliveryJobId={}", job.deliveryJobId, e)
                null
            }
        }
        record(destination, results)
        return jobs.size
    }

    /**
     * 배치의 결과를 bulk 한 번으로 기록한다 (ADR 0010-2). 기록하지 못한 작업(lease를 잃음)은 lease_lost로 센다.
     * 전파 지연은 claim 시점의 pendingSince부터 기록 시각까지다. IN_FLIGHT 중의 enqueue는 이미 있는 pendingSince를 늦추지 않는다.
     */
    private fun record(destination: String, results: List<Result>) {
        if (results.isEmpty()) return
        val now = clock.nowMillis()
        val recorded = try {
            timed(stage("staygate.delivery.store", destination, "record")) { recordWithRetry(results.map { it.outcome }, now) }
        } catch (e: RuntimeException) {
            // 결과를 끝내 기록하지 못했다 → lease(30초)를 기다리지 않게 잡은 작업을 바로 돌려놓는다 (Phase 3 리뷰 이월, 구현 명세 Q2).
            // 다음 회차가 같은 버전·같은 commandId로 다시 보내고 수신 측은 저장된 결과를 돌려준다 (중복 적용 없음)
            // 반영이 확인된 작업만 바로 돌려놓는다. 실패 결과(백오프·DLQ 판정)는 바로 다시 열면 그 판정이 사라지므로 lease 만료에 맡긴다 (코드 리뷰)
            val released = runCatching { store.release(results.filter { it.outcome is Confirmed }.map { it.outcome.job }, clock.nowMillis()) }
                .onFailure { log.error("전달 작업 반환도 실패, lease 만료를 기다린다 destination={}", destination, it) }
                .getOrDefault(0)
            count(destination, "record_failed")
            log.error("전달 결과 기록 실패 destination={} jobs={} released={}", destination, results.size, released, e)
            return
        }
        results.forEach { result ->
            val job = result.outcome.job
            if (job.deliveryJobId !in recorded) {
                count(destination, "lease_lost")
                return@forEach
            }
            if (result.outcome is Confirmed) job.pendingSince?.let { since -> recordPropagation(destination, since, now) }
            count(destination, result.label)
            val failed = result.outcome as? Failed
            if (failed?.dlq == true) log.warn("전달 DLQ deliveryJobId={} {} {} attempts={} {}", job.deliveryJobId, destination, job.resourceKey, job.attempts + 1, failed.error)
        }
        // 도어락 반영 확인 시각 (ADR 0013-9): 기록한 권한 결과만
        val credentials = results.mapNotNull { it.outcome as? Confirmed }
            .filter { it.job.resourceType == ResourceType.CREDENTIAL && it.job.deliveryJobId in recorded }
            .associate { it.job.resourceKey to it.confirmedVersion }
        if (credentials.isNotEmpty()) confirmations.record(credentials, now)
    }

    /**
     * 일시 오류(연결 끊김·primary 전환 등)면 기록을 다시 시도한다. 기록은 `_id + leaseToken` 조건이고 기록된 작업은 토큰을 지우므로
     * 앞 시도가 일부 반영됐어도 다시 해서 두 번 반영되지 않는다 (반영된 작업은 completedLeaseToken으로 기록된 것으로 센다).
     */
    private fun recordWithRetry(outcomes: List<DeliveryOutcome>, now: Instant): Set<String> {
        var attempt = 1
        while (true) {
            try {
                return store.recordAll(outcomes, now)
            } catch (e: RuntimeException) {
                if (attempt >= RECORD_ATTEMPTS) throw e
                log.warn("전달 결과 기록 일시 실패, 다시 시도 attempt={}", attempt, e)
                Thread.sleep(RECORD_RETRY_DELAY.toMillis() * attempt)
                attempt++
            }
        }
    }

    /** 작업 하나의 결과와 지표 결과 태그. */
    private class Result(val outcome: DeliveryOutcome, val label: String)

    /** 모든 채널의 진행 중 실행이 끝날 때까지 기다린다 (테스트·종료용). */
    fun awaitIdle(timeout: Duration) {
        val deadline = System.nanoTime() + timeout.toNanos()
        while (running.values.any { it.get() }) {
            check(System.nanoTime() < deadline) { "전달 실행이 $timeout 안에 끝나지 않았습니다" }
            Thread.sleep(20)
        }
    }

    /** 작업 하나를 보내고 결과를 만든다. 기록은 하지 않는다 (배치 끝에 [record]가 한 번에). */
    private fun process(job: OutboxDelivery, latest: LatestState?, readAt: Instant): Result {
        if (latest == null) {
            log.warn("리소스가 없어 보낼 상태가 없습니다 deliveryJobId={} {} {}", job.deliveryJobId, job.resourceType, job.resourceKey)
            return Result(Confirmed(job, job.targetVersion, job.lastCommandId, readAt), "missing")
        }
        if (latest.version <= job.sentVersion) return Result(Confirmed(job, job.sentVersion, job.lastCommandId, readAt), "superseded")
        val commandId = CommandIds.of(job.destination, job.resourceType, job.resourceKey, latest.version)
        return when (val result = timed(stage("staygate.delivery.send", job.destination)) { send(job.destination, latest, commandId) }) {
            is SendResult.Acknowledged -> {
                val label = when {
                    result.response.result == ApplyResult.STALE -> "stale"
                    result.response.replayed -> "replayed"
                    else -> "applied"
                }
                Result(Confirmed(job, result.response.appliedVersion, commandId, readAt), label)
            }
            is SendResult.Failed -> {
                val now = clock.nowMillis()
                val attempts = job.attempts + 1
                val dlq = !result.kind.retryable || attempts >= maxAttempts
                val next = if (dlq) now else now.plus(backoff.delay(attempts))
                val label = if (dlq) "dlq" else if (result.kind == FailureKind.TIMEOUT) "timeout" else "failed"
                Result(Failed(job, commandId, result.detail, next, dlq), label)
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
        is LatestState.Credential -> doorlockPort.send(
            latest.credentialId,
            CredentialCommand(commandId, latest.deviceId, latest.state, latest.validFrom.toString(), latest.validUntil.toString(), latest.version),
        )
    }

    private fun recordPropagation(destination: String, since: Instant, now: Instant) {
        val timer = propagation.computeIfAbsent(destination) {
            // 판정 기준(PLAN 6절, 정상 시 p95 < 2초) 경계를 버킷에 넣어 2초 미만 비율을 정확히 센다 (기본 경계는 1.79·2.15초)
            // 5분 경계: 도어락 진행성 판정 "상태 변경 후 5분 내 반영 비율" (PLAN 6절 Phase 4)
            Timer.builder("staygate.delivery.propagation").tag("destination", it).publishPercentileHistogram()
                .serviceLevelObjectives(PROPAGATION_TARGET, Duration.ofMinutes(5), Duration.ofMinutes(10), Duration.ofMinutes(15)).register(meterRegistry)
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
        val PROPAGATION_TARGET: Duration = Duration.ofSeconds(2)
        const val MAX_ROUNDS_PER_TICK = 50
        const val RECORD_ATTEMPTS = 3
        val RECORD_RETRY_DELAY: Duration = Duration.ofMillis(50)
    }
}
