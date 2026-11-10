package com.yuhoyuho.staygate.core.quote

import com.mongodb.client.model.IndexModel
import com.mongodb.client.model.IndexOptions
import com.mongodb.client.model.Indexes
import com.yuhoyuho.staygate.core.common.error.ErrorCode
import com.yuhoyuho.staygate.core.common.error.StayGateException
import com.yuhoyuho.staygate.core.common.mongo.CollectionSpec
import com.yuhoyuho.staygate.core.inventory.StayDates
import com.yuhoyuho.staygate.core.common.time.nowMillis
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.data.domain.Sort
import org.springframework.data.mongodb.core.MongoTemplate
import org.springframework.data.mongodb.core.query.Criteria
import org.springframework.data.mongodb.core.query.Query
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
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
        listOf(IndexModel(Indexes.ascending("roomTypeId", "date", "version"), IndexOptions().name("room_type_date_version").unique(true))),
    )

    /** TTL 없음 (ADR 0007-3): 만료된 Quote도 남아 있어야 409 QUOTE_EXPIRED를 줄 수 있다. */
    @Bean
    fun quotesSpec() = CollectionSpec(Quote.COLLECTION)
}

/** 요금 시드 (테스트·실험 준비용). Phase 5 전까지 요금을 바꾸는 유일한 경로. */
@Component
class RateOperations(private val mongoTemplate: MongoTemplate, private val clock: Clock) {

    fun seed(roomTypeId: String, date: LocalDate, price: Long, version: Int = 1, effectiveFrom: Instant = Instant.EPOCH): RateVersion =
        mongoTemplate.insert(RateVersion(roomTypeId = roomTypeId, date = StayDates.key(date), price = price, version = version, effectiveFrom = effectiveFrom))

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
