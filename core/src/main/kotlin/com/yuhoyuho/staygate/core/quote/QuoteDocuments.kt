package com.yuhoyuho.staygate.core.quote

import com.yuhoyuho.staygate.core.inventory.StayDates
import org.springframework.data.annotation.Id
import org.springframework.data.mongodb.core.mapping.Document
import java.time.Instant
import java.time.LocalDate

/** 요금 버전을 만든 주체 (ADR 0014 P-1). 기준가는 SEED·MANUAL에서만 나오고 BATCH는 기준가에서 파생된다. */
enum class RateSource { SEED, MANUAL, BATCH }

/**
 * 날짜별 요금 버전 (PLAN 5.6). 새 가격은 새 버전으로 추가하고 기존 버전은 고치지 않는다.
 * - 현재 요금 = `effectiveFrom <= now`인 버전 중 가장 높은 버전 (Phase 1 규칙 그대로)
 * - [pricingRunKey]: 배치 실행 키 `{runDate}#{trigger}`. 한 실행이 한 날짜에 만드는 버전은 최대 1개 (ADR 0014 P-1)
 * - Phase 1 문서에는 source·createdAt이 없다 → SEED / null로 읽는다
 */
@Document(RateVersion.COLLECTION)
data class RateVersion(
    @Id val id: String? = null,
    val roomTypeId: String,
    val date: String,
    val price: Long,
    val version: Int,
    val effectiveFrom: Instant,
    val source: RateSource = RateSource.SEED,
    val pricingRunKey: String? = null,
    val createdAt: Instant? = null,
) {
    companion object {
        const val COLLECTION = "rate_versions"
    }
}

data class NightlyPrice(val date: String, val price: Long, val rateVersionId: String)

/**
 * 가격 견적 (PLAN 5.6). HOLD의 객실 타입·숙박일·수량은 Quote에서만 가져온다.
 * 만료 전이면 여러 HOLD에 재사용할 수 있고, Phase 1은 만료돼도 지우지 않는다 (ADR 0007-2·3).
 * 금액은 원화 정수(Long).
 */
@Document(Quote.COLLECTION)
data class Quote(
    @Id val quoteId: String,
    val roomTypeId: String,
    val checkIn: String,
    val checkOut: String,
    val quantity: Int,
    val nightlyPrices: List<NightlyPrice>,
    val total: Long,
    val expiresAt: Instant,
    val createdAt: Instant,
) {
    /** `expiresAt <= now`면 만료. */
    fun isExpired(now: Instant): Boolean = !expiresAt.isAfter(now)

    fun checkInDate(): LocalDate = StayDates.parse(checkIn)

    fun checkOutDate(): LocalDate = StayDates.parse(checkOut)

    companion object {
        const val COLLECTION = "quotes"
    }
}
