package com.yuhoyuho.staygate.core.quote

import com.yuhoyuho.staygate.core.inventory.StayDates
import org.springframework.data.annotation.Id
import org.springframework.data.mongodb.core.mapping.Document
import java.time.Instant
import java.time.LocalDate

/**
 * 날짜별 요금 버전 (PLAN 5.6). 새 가격은 새 버전으로 추가하고 기존 버전은 고치지 않는다.
 * Phase 1은 날짜마다 버전 1개(고정 요금). 버전 변경·Batch는 Phase 5.
 */
@Document(RateVersion.COLLECTION)
data class RateVersion(
    @Id val id: String? = null,
    val roomTypeId: String,
    val date: String,
    val price: Long,
    val version: Int,
    val effectiveFrom: Instant,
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
