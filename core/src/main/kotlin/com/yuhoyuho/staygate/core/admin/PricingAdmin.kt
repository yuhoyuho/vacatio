package com.yuhoyuho.staygate.core.admin

import com.yuhoyuho.staygate.core.common.error.ErrorCode
import com.yuhoyuho.staygate.core.common.error.StayGateException
import com.yuhoyuho.staygate.core.common.time.PROPERTY_ZONE
import com.yuhoyuho.staygate.core.pricing.PricingJobConfig
import com.yuhoyuho.staygate.core.pricing.PricingRunView
import com.yuhoyuho.staygate.core.pricing.PricingRunner
import com.yuhoyuho.staygate.core.pricing.PricingSettings
import jakarta.annotation.PreDestroy
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import java.time.Clock
import java.time.LocalDate
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/** runDate가 없으면 숙소 시간대 오늘, trigger가 없으면 `manual`, horizonDays가 없으면 설정값. */
data class PricingRunRequest(val runDate: LocalDate? = null, val trigger: String? = null, val horizonDays: Int? = null)

data class PricingRunAccepted(val runKey: String)

data class PricingRunList(val items: List<PricingRunView>)

/**
 * 운영자 가격 배치 실행·조회 (ADR 0014 P-7).
 * - POST: 이미 끝났거나 돌고 있으면 바로 409. 아니면 전용 스레드 하나에 넘기고 202 (실행 결과는 GET으로 본다)
 * - 같은 요청 두 개가 거의 동시에 오면 둘 다 202를 받을 수 있다. 둘째는 실행 단계에서 409 조건으로 거절되고 로그만 남는다
 */
@RestController
@RequestMapping("/admin/pricing-runs")
class PricingAdminController(
    private val runner: PricingRunner,
    private val settings: PricingSettings,
    private val clock: Clock,
) {
    private val executor: ExecutorService = Executors.newSingleThreadExecutor { Thread(it, "pricing-admin") }

    @PostMapping
    @ResponseStatus(HttpStatus.ACCEPTED)
    fun start(@RequestBody request: PricingRunRequest): PricingRunAccepted {
        val runDate = request.runDate ?: LocalDate.now(clock.withZone(PROPERTY_ZONE))
        val trigger = request.trigger ?: MANUAL
        val params = try {
            runner.parameters(runDate, trigger, request.horizonDays ?: settings.horizonDays)
        } catch (e: IllegalArgumentException) {
            throw StayGateException(ErrorCode.INVALID_REQUEST, e.message ?: "잘못된 가격 배치 요청입니다")
        }
        runner.checkStartable(params)
        executor.submit {
            try {
                runner.run(params)
            } catch (e: Exception) {
                log.warn("운영자 가격 배치 실행 실패 runDate={} trigger={} 원인={}", runDate, trigger, e.toString())
            }
        }
        return PricingRunAccepted(PricingJobConfig.runKey(runDate, trigger))
    }

    @GetMapping
    fun recent(@RequestParam(defaultValue = "20") limit: Int): PricingRunList = PricingRunList(runner.recent(limit))

    @PreDestroy
    fun shutdown() {
        executor.shutdown()
    }

    private companion object {
        const val MANUAL = "manual"
        val log = LoggerFactory.getLogger(PricingAdminController::class.java)
    }
}
