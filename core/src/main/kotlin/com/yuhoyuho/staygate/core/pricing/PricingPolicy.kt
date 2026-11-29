package com.yuhoyuho.staygate.core.pricing

import java.math.BigDecimal
import java.math.RoundingMode

/** 점유율 [minOccupancy] 이상이면 기준가 × [multiplier]. */
data class PricingTier(val minOccupancy: BigDecimal, val multiplier: BigDecimal)

/**
 * 점유율 가격 공식 (ADR 0014 P-3). 목표 가격 = 기준가 × 점유율 구간 배수, 100원 단위 HALF_UP.
 * 점유율 = (held + confirmed) / total. 금액·비율은 부동소수 오차가 없게 BigDecimal로 계산한다.
 */
class PricingPolicy(private val tiers: List<PricingTier>) {

    init {
        require(tiers.isNotEmpty() && tiers.first().minOccupancy.signum() == 0) { "첫 구간은 점유율 0부터 시작해야 합니다: $tiers" }
        require(tiers.zipWithNext().all { (a, b) -> a.minOccupancy < b.minOccupancy }) { "구간은 점유율 오름차순이어야 합니다: $tiers" }
        require(tiers.all { it.multiplier.signum() > 0 }) { "배수는 0보다 커야 합니다: $tiers" }
    }

    /** @return 목표 가격. 총재고가 0이면 점유율을 정할 수 없으므로 null */
    fun target(basePrice: Long, sold: Int, total: Int): Long? {
        if (total <= 0) return null
        val occupancy = BigDecimal(sold).divide(BigDecimal(total), 6, RoundingMode.HALF_UP)
        val tier = tiers.last { occupancy >= it.minOccupancy }
        return BigDecimal(basePrice).multiply(tier.multiplier)
            .divide(UNIT, 0, RoundingMode.HALF_UP)
            .multiply(UNIT)
            .longValueExact()
    }

    companion object {
        private val UNIT = BigDecimal(100)

        /** `"0:1.00,0.5:1.15,0.8:1.30"` 형식 (설정값 `staygate.pricing.tiers`). */
        fun parse(spec: String): PricingPolicy = PricingPolicy(
            spec.split(',').map { part ->
                val (min, multiplier) = part.trim().split(':').map { BigDecimal(it.trim()) }
                PricingTier(min, multiplier)
            },
        )
    }
}
