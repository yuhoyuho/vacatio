package com.yuhoyuho.staygate.core.pricing

import com.yuhoyuho.staygate.core.common.mongo.CollectionSpec
import com.yuhoyuho.staygate.core.inventory.InventoryDay
import com.yuhoyuho.staygate.core.inventory.StayDates
import com.yuhoyuho.staygate.core.quote.RateOperations
import com.yuhoyuho.staygate.core.quote.RateSource
import com.mongodb.MongoException
import org.bson.Document
import org.slf4j.LoggerFactory
import org.springframework.batch.core.configuration.annotation.StepScope
import org.springframework.batch.core.job.Job
import org.springframework.batch.core.job.builder.JobBuilder
import org.springframework.batch.core.repository.JobRepository
import org.springframework.batch.core.step.Step
import org.springframework.batch.core.step.builder.StepBuilder
import org.springframework.batch.infrastructure.item.Chunk
import org.springframework.batch.infrastructure.item.ItemProcessor
import org.springframework.batch.infrastructure.item.ItemWriter
import org.springframework.batch.infrastructure.item.data.MongoCursorItemReader
import org.springframework.batch.infrastructure.item.data.builder.MongoCursorItemReaderBuilder
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.data.domain.Sort
import org.springframework.data.mongodb.core.MongoTemplate
import org.springframework.data.mongodb.core.query.Criteria
import org.springframework.data.mongodb.core.query.Query
import org.springframework.data.mongodb.core.query.Update
import org.springframework.stereotype.Component
import org.springframework.transaction.PlatformTransactionManager
import java.time.Duration
import java.time.LocalDate
import java.util.concurrent.atomic.AtomicInteger

/** 가격 배치 설정 (ADR 0014 P-3·P-4·P-9). */
@Component
class PricingSettings(
    @Value("\${staygate.pricing.tiers:0:1.00,0.5:1.15,0.8:1.30}") tiers: String,
    @Value("\${staygate.pricing.horizon-days:30}") val horizonDays: Int,
    @Value("\${staygate.pricing.chunk-size:50}") val chunkSize: Int,
    @Value("\${staygate.pricing.item-delay:0ms}") val itemDelay: Duration,
) {
    val policy: PricingPolicy = PricingPolicy.parse(tiers)
}

/**
 * Batch 메타데이터 스키마 (ADR 0014 P-6). Boot 초기화기(`schema.initialize`)는 존재 여부를 보지 않고 `create`를 실행해
 * 재기동에 실패하므로 끄고, 컬렉션은 [CollectionSpec]으로, 시퀀스는 `$setOnInsert` upsert로 멱등하게 만든다.
 * `MongoSequenceIncrementer`는 시퀀스 문서를 upsert하지 않으므로 잡을 시작하기 전에 매번 [ensureSequences]를 부른다.
 */
@Configuration(proxyBeanMethods = false)
class PricingBatchSchema {

    @Bean fun batchJobInstanceSpec() = CollectionSpec("BATCH_JOB_INSTANCE")

    @Bean fun batchJobExecutionSpec() = CollectionSpec("BATCH_JOB_EXECUTION")

    @Bean fun batchStepExecutionSpec() = CollectionSpec("BATCH_STEP_EXECUTION")

    @Bean fun batchSequencesSpec() = CollectionSpec(SEQUENCES)

    companion object {
        const val SEQUENCES = "BATCH_SEQUENCES"
        private val SEQUENCE_IDS = listOf("BATCH_JOB_INSTANCE_SEQ", "BATCH_JOB_EXECUTION_SEQ", "BATCH_STEP_EXECUTION_SEQ")

        fun ensureSequences(mongoTemplate: MongoTemplate) = SEQUENCE_IDS.forEach { id ->
            mongoTemplate.upsert(Query(Criteria.where("_id").`is`(id)), Update().setOnInsert("count", 0L), Document::class.java, SEQUENCES)
        }
    }
}

/** 배치가 만들 가격 하나. [pricingRunKey] = `{runDate}#{trigger}` (ADR 0014 P-4). */
data class PriceDecision(
    val roomTypeId: String,
    val date: LocalDate,
    val price: Long,
    val previousPrice: Long,
    val pricingRunKey: String,
)

/** 배치 실패로 던지는 예외. 청크 재시도 대상이 아니다 → 스텝이 FAILED로 끝난다. */
class InjectedPricingFailure(message: String) : RuntimeException(message)

/**
 * 장애 주입 (ADR 0014 P-9). [arm]한 건수만큼 쓴 다음 한 번 실패하고 꺼진다. 같은 JVM에서 재시작해도 다시 실패하지 않는다.
 * 설정값 `staygate.pricing.fault.fail-after-items`가 기동 시 초기값이다 (0이면 꺼짐).
 */
@Component
class PricingFaults(@Value("\${staygate.pricing.fault.fail-after-items:0}") failAfterItems: Int) {
    private val remaining = AtomicInteger(failAfterItems)

    @Volatile private var transient = false

    /** [failAfterItems]건 뒤 재시작해야만 끝나는 실패(프로세스 장애 흉내). */
    fun arm(failAfterItems: Int) {
        transient = false
        remaining.set(failAfterItems)
    }

    /** [failAfterItems]건 뒤 Mongo 쓰기 충돌과 같은 일시적 실패(TransientTransactionError 라벨). 실행기가 스스로 재시작해야 한다. */
    fun armTransient(failAfterItems: Int) {
        transient = true
        remaining.set(failAfterItems)
    }

    /** 한 건을 쓴 뒤 부른다. 남은 건수가 0이 되는 순간 한 번 실패한다. */
    fun afterWrite() {
        if (remaining.get() <= 0) return
        if (remaining.decrementAndGet() != 0) return
        if (!transient) throw InjectedPricingFailure("주입한 가격 배치 실패 (fail-after-items)")
        throw MongoException(112, "주입한 쓰기 충돌 (WriteConflict)").apply { addLabel(MongoException.TRANSIENT_TRANSACTION_ERROR_LABEL) }
    }
}

/**
 * 날짜 하나의 가격을 정한다 (ADR 0014 P-3). 바꿀 필요가 없으면 null(필터).
 * 기준가는 SEED·MANUAL 최고 버전, 비교 대상은 지금 적용 중인 버전이다.
 * StepScope 프록시(CGLIB)가 상속해야 하므로 open이다.
 */
open class PricingProcessor(
    private val rates: RateOperations,
    private val settings: PricingSettings,
    private val pricingRunKey: String,
) : ItemProcessor<InventoryDay, PriceDecision> {

    override fun process(day: InventoryDay): PriceDecision? {
        if (!settings.itemDelay.isZero) Thread.sleep(settings.itemDelay)
        val date = StayDates.parse(day.date)
        val base = rates.base(day.roomTypeId, date) ?: return null.also { log.warn("기준 요금 없음 roomTypeId={} date={}", day.roomTypeId, day.date) }
        val current = rates.current(day.roomTypeId, listOf(date))[date] ?: return null
        val target = settings.policy.target(base.price, day.held + day.confirmed, day.total) ?: return null
        if (target == current.price) return null
        return PriceDecision(day.roomTypeId, date, target, current.price, pricingRunKey)
    }

    private companion object {
        val log = LoggerFactory.getLogger(PricingProcessor::class.java)
    }
}

/**
 * 청크 트랜잭션 안에서 BATCH 버전을 추가한다 (ADR 0014 P-2·P-5). 같은 실행 키가 이미 있으면 쓰지 않는다.
 * 버전 번호 충돌·쓰기 충돌은 잡지 않는다 → 트랜잭션이 abort되고 스텝이 FAILED로 끝난다. PricingRunner가 같은 파라미터로
 * 재시작하면 커밋된 위치부터 새 트랜잭션으로 이어 간다 (ADR 0014 P-5 개정).
 */
class PricingWriter(private val rates: RateOperations, private val faults: PricingFaults) : ItemWriter<PriceDecision> {

    override fun write(chunk: Chunk<out PriceDecision>) {
        chunk.items.forEach { d ->
            rates.appendOnce(d.roomTypeId, d.date, d.price, RateSource.BATCH, d.pricingRunKey)
            faults.afterWrite()
        }
    }
}

/**
 * `dailyPricingJob` (ADR 0014 P-4·P-5). 스텝 하나, 청크 [PricingSettings.chunkSize].
 * - reader: `inventory_days`를 `[runDate, runDate + horizonDays)`로 걸러 (roomTypeId, date, _id) 순으로 읽는다. 읽은 건수가 재시작 위치다
 * - 트랜잭션 관리자: 앱의 Mongo 트랜잭션 관리자 → 청크의 요금 버전과 스텝 메타데이터가 함께 커밋된다
 */
@Configuration(proxyBeanMethods = false)
class PricingJobConfig {

    @Bean
    @StepScope
    fun pricingReader(
        mongoTemplate: MongoTemplate,
        @Value("#{jobParameters['runDate']}") runDate: String,
        @Value("#{jobParameters['horizonDays']}") horizonDays: String,
    ): MongoCursorItemReader<InventoryDay> {
        val from = LocalDate.parse(runDate)
        val until = from.plusDays(horizonDays.toLong())
        return MongoCursorItemReaderBuilder<InventoryDay>()
            .name("pricingReader")
            .template(mongoTemplate)
            .targetType(InventoryDay::class.java)
            .query(Query(Criteria.where("date").gte(StayDates.key(from)).lt(StayDates.key(until))))
            .sorts(linkedMapOf("roomTypeId" to Sort.Direction.ASC, "date" to Sort.Direction.ASC, "_id" to Sort.Direction.ASC))
            .build()
    }

    @Bean
    @StepScope
    fun pricingProcessor(
        rates: RateOperations,
        settings: PricingSettings,
        @Value("#{jobParameters['runDate']}") runDate: String,
        @Value("#{jobParameters['trigger']}") trigger: String,
    ): PricingProcessor = PricingProcessor(rates, settings, runKey(LocalDate.parse(runDate), trigger))

    @Bean
    fun pricingWriter(rates: RateOperations, faults: PricingFaults) = PricingWriter(rates, faults)

    @Bean
    fun dailyPricingStep(
        jobRepository: JobRepository,
        transactionManager: PlatformTransactionManager,
        settings: PricingSettings,
        pricingReader: MongoCursorItemReader<InventoryDay>,
        pricingProcessor: PricingProcessor,
        pricingWriter: PricingWriter,
    ): Step = StepBuilder(STEP, jobRepository)
        .chunk<InventoryDay, PriceDecision>(settings.chunkSize)
        .transactionManager(transactionManager)
        .reader(pricingReader)
        .processor(pricingProcessor)
        .writer(pricingWriter)
        // 청크 재시도(faultTolerant().retry)는 쓰지 않는다: Batch 6은 abort된 같은 트랜잭션 안에서 쓰기만 다시 시도해
        // Mongo 쓰기 충돌에서 항상 소진된다 (Phase 5 TS). 일시적 실패는 PricingRunner가 같은 파라미터로 재시작한다
        .build()

    @Bean
    fun dailyPricingJob(jobRepository: JobRepository, dailyPricingStep: Step): Job =
        JobBuilder(JOB, jobRepository).start(dailyPricingStep).build()

    companion object {
        const val JOB = "dailyPricingJob"
        const val STEP = "dailyPricingStep"

        fun runKey(runDate: LocalDate, trigger: String) = "$runDate#$trigger"
    }
}
