package com.yuhoyuho.staygate.core.quote

import com.mongodb.client.model.IndexModel
import com.mongodb.client.model.IndexOptions
import com.mongodb.client.model.Indexes
import com.yuhoyuho.staygate.core.common.error.ErrorCode
import com.yuhoyuho.staygate.core.common.error.StayGateException
import com.yuhoyuho.staygate.core.common.mongo.CollectionSpec
import com.yuhoyuho.staygate.core.inventory.StayDates
import com.yuhoyuho.staygate.core.common.time.nowMillis
import io.micrometer.core.instrument.MeterRegistry
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.dao.DuplicateKeyException
import org.springframework.data.domain.Sort
import org.springframework.data.mongodb.SessionSynchronization
import org.springframework.data.mongodb.core.MongoTemplate
import org.springframework.data.mongodb.core.query.Criteria
import org.springframework.data.mongodb.core.query.Query
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

@Configuration(proxyBeanMethods = false)
class QuoteSchema {

    @Bean
    fun rateVersionsSpec() = CollectionSpec(
        RateVersion.COLLECTION,
        listOf(
            IndexModel(Indexes.ascending("roomTypeId", "date", "version"), IndexOptions().name(VERSION_INDEX).unique(true)),
            // 배치 실행 키 중복 차단 (ADR 0014 P-1). 시드·운영자 버전에는 키가 없으므로 partial
            IndexModel(
                Indexes.ascending("roomTypeId", "date", "pricingRunKey"),
                IndexOptions().name(RUN_KEY_INDEX).unique(true).partialFilterExpression(org.bson.Document("pricingRunKey", org.bson.Document("\$exists", true))),
            ),
        ),
    )

    /** TTL 없음 (ADR 0007-3): 만료된 Quote도 남아 있어야 409 QUOTE_EXPIRED를 줄 수 있다. */
    @Bean
    fun quotesSpec() = CollectionSpec(Quote.COLLECTION)
}

internal const val VERSION_INDEX = "room_type_date_version"
internal const val RUN_KEY_INDEX = "room_type_date_run_key"

/**
 * 요금 버전 읽기·추가 (PLAN 5.6, ADR 0014 P-1·P-2). 기존 버전은 절대 고치지 않는다.
 * - [seed]: 테스트·실험 준비용. 버전 번호와 미래 effectiveFrom을 직접 정할 수 있는 유일한 경로
 * - [append]: 운영자 변경·배치. `최고 버전 + 1`, `effectiveFrom = now`
 */
@Component
class RateOperations(private val mongoTemplate: MongoTemplate, private val clock: Clock, private val meterRegistry: MeterRegistry) {

    /**
     * 트랜잭션 세션에 묶이지 않는 읽기 (ADR 0014 P-2 개정). 배치 청크 트랜잭션은 시작 시점 스냅샷을 보므로, 그 안에서 최고 버전을 읽으면
     * 청크가 도는 동안 커밋된 운영자 변경과 같은 번호를 써서 WriteConflict가 난다 (CI에서 재시작 3회 모두 소진, Phase 5 TS).
     * 최신 커밋 값으로 번호를 정하면 충돌 창이 청크 전체에서 삽입 순간으로 줄어든다. 중복은 여전히 고유 인덱스가 막는다.
     */
    private val committedReads = MongoTemplate(mongoTemplate.mongoDatabaseFactory, mongoTemplate.converter)
        .apply { setSessionSynchronization(SessionSynchronization.NEVER) }

    init {
        // 충돌이 한 번도 없어도 0으로 내보낸다 (대시보드가 "데이터 없음" 대신 0을 보이게)
        meterRegistry.counter("staygate.rates.version.conflicts")
    }

    fun seed(roomTypeId: String, date: LocalDate, price: Long, version: Int = 1, effectiveFrom: Instant = Instant.EPOCH): RateVersion =
        mongoTemplate.insert(RateVersion(roomTypeId = roomTypeId, date = StayDates.key(date), price = price, version = version, effectiveFrom = effectiveFrom))

    /**
     * 트랜잭션 밖에서 버전을 추가한다. 동시 추가로 버전 번호가 겹치면 다시 계산한다 (최대 [MAX_ATTEMPTS]회, 다 쓰면 RETRY_LATER).
     * 같은 [pricingRunKey]가 이미 있으면 새 버전 없이 그 버전을 돌려준다.
     */
    fun append(roomTypeId: String, date: LocalDate, price: Long, source: RateSource, pricingRunKey: String? = null): RateVersion {
        repeat(MAX_ATTEMPTS) {
            try {
                return appendOnce(roomTypeId, date, price, source, pricingRunKey)
            } catch (e: DuplicateKeyException) {
                if (e.isIndex(RUN_KEY_INDEX)) return findByRunKey(roomTypeId, date, pricingRunKey!!)!!
                if (!e.isIndex(VERSION_INDEX)) throw e
                meterRegistry.counter("staygate.rates.version.conflicts").increment()
            }
        }
        throw StayGateException(ErrorCode.RETRY_LATER, "같은 날짜의 요금 변경이 몰려 처리하지 못했습니다. 잠시 후 다시 시도하세요")
    }

    /**
     * 한 번만 시도한다. 배치 청크 트랜잭션 안에서 쓴다: 트랜잭션 안의 쓰기 오류는 트랜잭션 전체를 abort하므로
     * 여기서 잡지 않고 청크 재시도에 맡긴다 (ADR 0014 P-2·P-5). 실행 키가 이미 있으면 쓰기 없이 그 버전을 돌려준다.
     */
    fun appendOnce(roomTypeId: String, date: LocalDate, price: Long, source: RateSource, pricingRunKey: String? = null): RateVersion {
        if (price <= 0) throw StayGateException(ErrorCode.INVALID_REQUEST, "요금은 0보다 커야 합니다 (price=$price)")
        require((source == RateSource.BATCH) == (pricingRunKey != null)) { "배치 버전만 실행 키를 가진다 source=$source key=$pricingRunKey" }
        pricingRunKey?.let { key -> findByRunKey(roomTypeId, date, key)?.let { return it } }

        val now = clock.nowMillis()
        val top = latest(roomTypeId, date)?.version
            ?: throw StayGateException(ErrorCode.RATE_NOT_FOUND, "바꿀 요금이 없습니다 roomTypeId=$roomTypeId date=$date (시드가 먼저 있어야 한다)")
        val created = mongoTemplate.insert(
            RateVersion(
                roomTypeId = roomTypeId, date = StayDates.key(date), price = price, version = top + 1, effectiveFrom = now,
                source = source, pricingRunKey = pricingRunKey, createdAt = now,
            ),
        )
        countCreated(source)
        return created
    }

    /**
     * 트랜잭션 안(배치 청크)에서는 커밋된 뒤에만 센다 → 롤백된 추가는 지표에 남지 않는다.
     * 이름에 `created`를 쓰지 않는다: Prometheus 클라이언트가 `_created`를 예약 접미사로 보고 떼어 낸다 (Phase 5 TS).
     */
    private fun countCreated(source: RateSource) {
        val increment = { meterRegistry.counter("staygate.rates.versions.appended", "source", source.name.lowercase()).increment() }
        if (!TransactionSynchronizationManager.isSynchronizationActive()) return increment()
        TransactionSynchronizationManager.registerSynchronization(object : TransactionSynchronization {
            override fun afterCommit() = increment()
        })
    }

    /** 기준가 (ADR 0014 P-3): 적용이 시작된 SEED·MANUAL 버전 중 가장 높은 버전. */
    fun base(roomTypeId: String, date: LocalDate): RateVersion? = mongoTemplate.findOne(
        Query(
            Criteria.where("roomTypeId").`is`(roomTypeId).and("date").`is`(StayDates.key(date))
                .and("effectiveFrom").lte(clock.instant())
                .and("source").nin(RateSource.BATCH.name),
        ).with(Sort.by(Sort.Direction.DESC, "version")).limit(1),
        RateVersion::class.java,
    )

    /** 최고 버전은 트랜잭션 스냅샷이 아니라 최신 커밋 값에서 읽는다 ([committedReads]). */
    private fun latest(roomTypeId: String, date: LocalDate): RateVersion? = committedReads.findOne(
        Query(Criteria.where("roomTypeId").`is`(roomTypeId).and("date").`is`(StayDates.key(date)))
            .with(Sort.by(Sort.Direction.DESC, "version")).limit(1),
        RateVersion::class.java,
    )

    private fun findByRunKey(roomTypeId: String, date: LocalDate, key: String): RateVersion? = mongoTemplate.findOne(
        Query(Criteria.where("roomTypeId").`is`(roomTypeId).and("date").`is`(StayDates.key(date)).and("pricingRunKey").`is`(key)),
        RateVersion::class.java,
    )

    private fun DuplicateKeyException.isIndex(name: String) = message?.contains("index: $name ") == true

    private companion object {
        const val MAX_ATTEMPTS = 5
    }

    /** 날짜마다 적용이 시작된(`effectiveFrom <= now`) 버전 중 가장 높은 버전. 숙박일 수와 관계없이 쿼리 한 번. 없는 날짜는 빠진다. */
    fun current(roomTypeId: String, dates: List<LocalDate>): Map<LocalDate, RateVersion> = mongoTemplate.find(
        Query(
            Criteria.where("roomTypeId").`is`(roomTypeId)
                .and("date").`in`(dates.map(StayDates::key))
                .and("effectiveFrom").lte(clock.instant()),
        ).with(Sort.by(Sort.Direction.DESC, "version")),
        RateVersion::class.java,
    ).groupBy { StayDates.parse(it.date) }.mapValues { (_, versions) -> versions.first() }
}

data class QuoteRequest(
    val roomTypeId: String,
    val checkIn: LocalDate,
    val checkOut: LocalDate,
    val quantity: Int? = null,
)

/** 고정 요금 견적 발급 (구현 명세 5.1). */
@Service
class QuoteService(
    private val mongoTemplate: MongoTemplate,
    private val rates: RateOperations,
    private val clock: Clock,
    @Value("\${staygate.quote.ttl:15m}") private val ttl: Duration,
) {

    fun issue(request: QuoteRequest): Quote {
        val quantity = request.quantity ?: 1
        if (quantity != 1) throw StayGateException(ErrorCode.QUANTITY_NOT_SUPPORTED, "예약당 객실은 1실만 지원합니다 (quantity=$quantity)")
        if (!request.checkOut.isAfter(request.checkIn)) {
            throw StayGateException(ErrorCode.INVALID_REQUEST, "체크아웃은 체크인보다 늦어야 합니다")
        }

        val nights = StayDates.nights(request.checkIn, request.checkOut)
        val current = rates.current(request.roomTypeId, nights)
        val nightlyPrices = nights.map { night ->
            val rate = current[night]
                ?: throw StayGateException(ErrorCode.RATE_NOT_FOUND, "요금이 없습니다 roomTypeId=${request.roomTypeId} date=$night")
            NightlyPrice(rate.date, rate.price, rate.id!!)
        }

        val now = clock.nowMillis()
        return mongoTemplate.insert(
            Quote(
                quoteId = UUID.randomUUID().toString(),
                roomTypeId = request.roomTypeId,
                checkIn = StayDates.key(request.checkIn),
                checkOut = StayDates.key(request.checkOut),
                quantity = quantity,
                nightlyPrices = nightlyPrices,
                total = nightlyPrices.sumOf { it.price },
                expiresAt = now.plus(ttl),
                createdAt = now,
            ),
        )
    }

    fun find(quoteId: String): Quote? = mongoTemplate.findById(quoteId, Quote::class.java)
}
