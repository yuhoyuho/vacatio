package com.yuhoyuho.staygate.core.admin

import com.yuhoyuho.staygate.core.common.error.StayGateException
import com.yuhoyuho.staygate.core.reservation.ReservationResponse
import com.yuhoyuho.staygate.core.reservation.TransitionService
import io.micrometer.core.instrument.MeterRegistry
import org.slf4j.LoggerFactory
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RestController

/**
 * 프런트 데스크 체크인·체크아웃 (ADR 0013-12). 운영자 작업이라 `/admin` 아래에 두고 AdminTokenFilter가 X-Admin-Token을 검사한다.
 * 체크아웃이 출입 권한을 회수한다. 잘못된 상태는 409 INVALID_TRANSITION, 같은 요청을 다시 보내면 현재 상태를 그대로 돌려준다.
 */
@RestController
class FrontDeskController(private val transitions: TransitionService, private val meterRegistry: MeterRegistry) {

    @PostMapping("/admin/reservations/{reservationId}/check-in")
    fun checkIn(@PathVariable reservationId: String): ReservationResponse = act("check_in", reservationId) { transitions.checkIn(reservationId) }

    @PostMapping("/admin/reservations/{reservationId}/check-out")
    fun checkOut(@PathVariable reservationId: String): ReservationResponse = act("check_out", reservationId) { transitions.checkOut(reservationId) }

    private fun act(action: String, reservationId: String, block: () -> ReservationResponse): ReservationResponse = try {
        block().also {
            outcome(action, "ok")
            log.info("프런트 {} reservationId={} 결과={}", action, reservationId, it.status)
        }
    } catch (e: StayGateException) {
        outcome(action, e.code.name.lowercase())
        throw e
    }

    private fun outcome(action: String, outcome: String) =
        meterRegistry.counter("staygate.admin.actions", "action", action, "outcome", outcome).increment()

    private companion object {
        val log = LoggerFactory.getLogger(FrontDeskController::class.java)
    }
}
