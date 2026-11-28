package com.yuhoyuho.staygate.core.admin

import com.yuhoyuho.staygate.core.quote.RateOperations
import com.yuhoyuho.staygate.core.quote.RateSource
import com.yuhoyuho.staygate.core.quote.RateVersion
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import java.time.Instant
import java.time.LocalDate

data class RateChangeRequest(val roomTypeId: String, val date: LocalDate, val price: Long)

data class RateVersionView(
    val rateVersionId: String,
    val roomTypeId: String,
    val date: String,
    val price: Long,
    val version: Int,
    val source: RateSource,
    val effectiveFrom: Instant,
) {
    companion object {
        fun of(r: RateVersion) = RateVersionView(r.id!!, r.roomTypeId, r.date, r.price, r.version, r.source, r.effectiveFrom)
    }
}

/**
 * 운영자 요금 변경 (ADR 0014 P-7). 기존 버전은 고치지 않고 MANUAL 버전을 추가한다 → 다음 견적부터 적용되고,
 * 이미 발급된 견적·예약 스냅샷은 그대로다 (PLAN 5.6). 새 기준가가 되므로 다음 가격 배치는 이 값에서 배수를 계산한다.
 */
@RestController
class RateAdminController(private val rates: RateOperations) {

    @PostMapping("/admin/rate-versions")
    @ResponseStatus(HttpStatus.CREATED)
    fun change(@RequestBody request: RateChangeRequest): RateVersionView =
        RateVersionView.of(rates.append(request.roomTypeId, request.date, request.price, RateSource.MANUAL)).also {
            log.info("운영자 요금 변경 roomTypeId={} date={} price={} version={}", it.roomTypeId, it.date, it.price, it.version)
        }

    private companion object {
        val log = LoggerFactory.getLogger(RateAdminController::class.java)
    }
}
