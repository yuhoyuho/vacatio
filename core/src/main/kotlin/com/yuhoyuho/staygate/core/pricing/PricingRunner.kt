package com.yuhoyuho.staygate.core.pricing

import com.yuhoyuho.staygate.core.common.error.ErrorCode
import com.yuhoyuho.staygate.core.common.error.StayGateException
import com.yuhoyuho.staygate.core.common.time.PROPERTY_ZONE
import com.yuhoyuho.staygate.core.common.tx.TxRunner
import com.yuhoyuho.staygate.core.common.tx.hasMongoLabel
import io.micrometer.core.instrument.MeterRegistry
import org.slf4j.LoggerFactory
import org.springframework.batch.core.BatchStatus
import org.springframework.batch.core.job.Job
import org.springframework.batch.core.job.JobExecution
import org.springframework.batch.core.job.parameters.JobParameters
import org.springframework.batch.core.job.parameters.JobParametersBuilder
import org.springframework.batch.core.launch.JobExecutionAlreadyRunningException
import org.springframework.batch.core.launch.JobInstanceAlreadyCompleteException
import org.springframework.batch.core.launch.JobOperator
import org.springframework.batch.core.repository.JobRepository
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.context.event.ApplicationReadyEvent
import org.springframework.context.event.EventListener
import org.springframework.dao.DuplicateKeyException
import org.springframework.data.mongodb.core.MongoTemplate
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import java.time.Clock
import java.time.Duration
import java.time.LocalDate
import java.time.LocalDateTime

/** 가격 배치 실행 하나의 요약 (운영자 API 응답·테스트 판정). */
data class PricingRunView(
    val executionId: Long,
    val runKey: String,
    val status: BatchStatus,
    val exitCode: String,
    val readCount: Long,
    val writeCount: Long,
    val filterCount: Long,
    val rollbackCount: Long,
    val startTime: LocalDateTime?,
    val endTime: LocalDateTime?,
) {
    companion object {
        fun of(e: JobExecution): PricingRunView {
            // Batch 6.0.6 Mongo 저장소의 getJobExecutions는 같은 스텝 실행(같은 id)을 두 번 붙여 돌려준다 (Phase 5 TS) → id로 한 번만 센다
            val steps = e.stepExecutions.distinctBy { it.id }
            return PricingRunView(
                executionId = e.id,
                runKey = PricingJobConfig.runKey(LocalDate.parse(e.jobParameters.getString(RUN_DATE)), e.jobParameters.getString(TRIGGER)!!),
                status = e.status,
                exitCode = e.exitStatus.exitCode,
                readCount = steps.sumOf { it.readCount },
                writeCount = steps.sumOf { it.writeCount },
                filterCount = steps.sumOf { it.filterCount },
                rollbackCount = steps.sumOf { it.rollbackCount },
                startTime = e.startTime,
                endTime = e.endTime,
            )
        }
    }
}

internal const val RUN_DATE = "runDate"
internal const val TRIGGER = "trigger"
internal const val HORIZON_DAYS = "horizonDays"

/**
 * 가격 배치 실행 (ADR 0014 P-4·P-7·P-8).
 * - 식별 파라미터: runDate, trigger → 같은 값이 COMPLETED면 409, 실행 중이면 409, FAILED면 같은 파라미터로 시작할 때 재시작
 * - 실행은 호출한 스레드에서 동기로 돈다 (스케줄·테스트). 운영자 API는 별도 실행기에서 이 메서드를 부른다
 */
@Service
class PricingRunner(
    private val jobOperator: JobOperator,
    private val jobRepository: JobRepository,
    private val dailyPricingJob: Job,
    private val mongoTemplate: MongoTemplate,
    private val settings: PricingSettings,
    private val meterRegistry: MeterRegistry,
    private val clock: Clock,
) {

    init {
        meterRegistry.counter("staygate.pricing.auto.restarts") // 재시작이 없어도 0으로 내보낸다
    }

    fun parameters(runDate: LocalDate, trigger: String, horizonDays: Int): JobParameters {
        require(trigger.isNotBlank() && '#' !in trigger) { "trigger는 비어 있거나 '#'을 포함할 수 없습니다: $trigger" }
        require(horizonDays in 1..MAX_HORIZON_DAYS) { "horizonDays는 1~$MAX_HORIZON_DAYS 입니다: $horizonDays" }
        return JobParametersBuilder()
            .addString(RUN_DATE, runDate.toString(), true)
            .addString(TRIGGER, trigger, true)
            .addString(HORIZON_DAYS, horizonDays.toString(), false)
            .toJobParameters()
    }

    /** 시작 전 검사: 이미 끝났거나 돌고 있으면 409. 운영자 API가 비동기로 넘기기 전에 먼저 부른다. */
    fun checkStartable(params: JobParameters) {
        val last = jobRepository.getLastJobExecution(PricingJobConfig.JOB, params) ?: return
        when {
            last.status == BatchStatus.COMPLETED -> throw alreadyCompleted(params)
            last.isRunning -> throw inProgress(params)
        }
    }

    fun run(runDate: LocalDate, trigger: String = SCHEDULED, horizonDays: Int = settings.horizonDays): PricingRunView =
        run(parameters(runDate, trigger, horizonDays))

    fun run(params: JobParameters): PricingRunView {
        checkStartable(params)
        PricingBatchSchema.ensureSequences(mongoTemplate)
        var execution = start(params)
        var restarts = 0
        // 쓰기 충돌·버전 번호 충돌로 실패하면 같은 파라미터로 재시작한다 → 커밋된 위치부터 새 트랜잭션 (ADR 0014 P-5 개정)
        while (execution.status == BatchStatus.FAILED && restarts < MAX_AUTO_RESTARTS && execution.allFailureExceptions.any(::isTransient)) {
            restarts++
            meterRegistry.counter("staygate.pricing.auto.restarts").increment()
            log.info("가격 배치 일시적 실패 → 재시작 {}/{} runKey={}", restarts, MAX_AUTO_RESTARTS, params.runKey())
            Thread.sleep(RESTART_BACKOFF.multipliedBy(restarts.toLong()))
            execution = start(params)
        }
        val view = PricingRunView.of(execution)
        meterRegistry.counter("staygate.pricing.runs", "status", view.status.name.lowercase()).increment()
        log.info(
            "가격 배치 runKey={} status={} read={} write={} filter={} rollback={}",
            view.runKey, view.status, view.readCount, view.writeCount, view.filterCount, view.rollbackCount,
        )
        if (view.status != BatchStatus.COMPLETED) {
            log.warn("가격 배치 실패 runKey={} 원인={}", view.runKey, execution.allFailureExceptions.map { it.toString() })
        }
        return view
    }

    private fun start(params: JobParameters): JobExecution = try {
        jobOperator.start(dailyPricingJob, params)
    } catch (e: JobInstanceAlreadyCompleteException) {
        throw alreadyCompleted(params)
    } catch (e: JobExecutionAlreadyRunningException) {
        throw inProgress(params)
    }

    /** 다시 하면 성공할 수 있는 실패: Mongo TransientTransactionError(WriteConflict 등) 또는 동시 추가로 인한 버전 번호 충돌. */
    private fun isTransient(e: Throwable): Boolean =
        e.hasMongoLabel(TxRunner.TRANSIENT_TRANSACTION_ERROR) ||
            generateSequence(e) { it.cause.takeIf { c -> c !== it } }.any { it is DuplicateKeyException }

    /** 최근 실행 (실행 id 내림차순). 실행 키 하나에 재시작으로 실행이 여러 개면 모두 나온다. */
    fun recent(limit: Int): List<PricingRunView> =
        jobRepository.getJobInstances(PricingJobConfig.JOB, 0, limit.coerceIn(1, MAX_LIMIT))
            .flatMap { jobRepository.getJobExecutions(it) }
            .sortedByDescending { it.id }
            .take(limit.coerceIn(1, MAX_LIMIT))
            .map(PricingRunView::of)

    /**
     * 프로세스가 강제 종료돼 STARTED로 남은 실행을 FAILED로 바꾼다 (ADR 0014 P-8). 그래야 같은 파라미터로 재시작할 수 있다.
     * 단일 인스턴스 전제: 앱이 막 떴다면 이 JVM 밖에서 돌고 있는 실행은 없다.
     */
    fun recoverStale(): Int {
        val stale = jobRepository.findRunningJobExecutions(PricingJobConfig.JOB)
        stale.forEach { execution ->
            jobOperator.recover(execution)
            log.warn("중단된 가격 배치 실행을 FAILED로 처리 executionId={} params={}", execution.id, execution.jobParameters)
        }
        return stale.size
    }

    /** 매일 00:10 (숙소 시간대) runDate = 오늘, trigger = scheduled (ADR 0014 P-7). 하루 한 번만 성공한다. */
    @Scheduled(cron = "\${staygate.pricing.cron:0 10 0 * * *}", zone = "Asia/Seoul")
    fun runScheduled() {
        val today = LocalDate.now(clock.withZone(PROPERTY_ZONE))
        try {
            run(today)
        } catch (e: StayGateException) {
            log.info("예약 가격 배치 건너뜀 runDate={} 이유={}", today, e.code)
        }
    }

    private fun alreadyCompleted(params: JobParameters) = StayGateException(
        ErrorCode.PRICING_RUN_ALREADY_COMPLETED,
        "이미 끝난 가격 배치입니다 runKey=${params.runKey()} (다시 돌리려면 trigger를 바꾸세요)",
    )

    private fun inProgress(params: JobParameters) =
        StayGateException(ErrorCode.PRICING_RUN_IN_PROGRESS, "실행 중인 가격 배치입니다 runKey=${params.runKey()}")

    private fun JobParameters.runKey() = PricingJobConfig.runKey(LocalDate.parse(getString(RUN_DATE)), getString(TRIGGER)!!)

    companion object {
        const val SCHEDULED = "scheduled"
        private const val MAX_HORIZON_DAYS = 366
        private const val MAX_LIMIT = 100
        private const val MAX_AUTO_RESTARTS = 3
        private val RESTART_BACKOFF: Duration = Duration.ofMillis(50)
        private val log = LoggerFactory.getLogger(PricingRunner::class.java)
    }
}

/**
 * 앱이 뜬 직후 중단된 가격 배치 실행을 정리한다 (ADR 0014 P-8).
 * 시작 시 Mongo 작업이므로 인덱스 생성과 같은 스위치(`staygate.mongo.schema-init`)로 끈다 (인프라 없이 도는 배선 테스트).
 */
@Component
@ConditionalOnProperty(name = ["staygate.mongo.schema-init"], havingValue = "true", matchIfMissing = true)
class PricingStartupRecovery(private val runner: PricingRunner) {

    @EventListener(ApplicationReadyEvent::class)
    fun recover() {
        runner.recoverStale()
    }
}
