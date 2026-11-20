package com.yuhoyuho.staygate.channelsim.receive

import com.yuhoyuho.staygate.channelsim.modelb.ModelBChannel
import com.yuhoyuho.staygate.channelsim.fault.Fault
import com.yuhoyuho.staygate.channelsim.fault.FaultInjector
import com.yuhoyuho.staygate.contracts.channel.ApplyResponse
import com.yuhoyuho.staygate.contracts.channel.ApplyResult
import com.yuhoyuho.staygate.contracts.channel.InventoryCommand
import com.yuhoyuho.staygate.contracts.channel.InventoryEntry
import com.yuhoyuho.staygate.contracts.channel.ReservationEntry
import com.yuhoyuho.staygate.contracts.channel.ReservationStatusCommand
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ResponseStatusException

/**
 * 유형 1 수신 계약 (구현 명세 5.1). core → 채널 명령을 받고, 대사·검사기에 노출 상태를 보여준다.
 * 200 APPLIED / 409 STALE / 404 알 수 없는 채널·없는 리소스 / 400 본문 오류 (core는 400을 계약 오류로 보고 DLQ로 보낸다)
 */
@RestController
class ReceiveController(private val store: ChannelStore, private val faults: FaultInjector, private val modelB: ModelBChannel) {

    @PutMapping("/channels/{channel}/inventory/{roomTypeId}/{date}")
    fun putInventory(
        @PathVariable channel: String,
        @PathVariable roomTypeId: String,
        @PathVariable date: String,
        @RequestBody command: InventoryCommand,
    ): ResponseEntity<ApplyResponse> {
        val state = state(channel)
        require(DATE.matches(date), "date는 yyyy-MM-dd여야 합니다")
        require(command.available >= 0, "available은 0 이상이어야 합니다")
        validate(command.commandId, command.version)
        return withFaults(channel) { state.applyInventory(roomTypeId, date, command) }
    }

    @PutMapping("/channels/{channel}/reservations/{reservationId}")
    fun putReservation(
        @PathVariable channel: String,
        @PathVariable reservationId: String,
        @RequestBody command: ReservationStatusCommand,
    ): ResponseEntity<ApplyResponse> {
        val state = state(channel)
        require(command.status.isNotBlank() && command.externalReservationId.isNotBlank(), "status·externalReservationId가 필요합니다")
        validate(command.commandId, command.version)
        return withFaults(channel) {
            state.applyReservation(reservationId, command).also {
                // 모델 B: 거절(REJECTING)을 처음 반영했을 때만 외부에서 취소하고 취소 웹훅을 보낸다 (재전송·STALE은 무시)
                if (it.result == ApplyResult.APPLIED && !it.replayed) modelB.onReservationStatus(channel, command)
            }
        }
    }

    /**
     * 채널의 노출 재고 전체 (core 대사가 쓴다). 실제 채널처럼 실패·타임아웃 장애를 받는다.
     * 응답 유실·지연 적용은 조회에는 의미가 없어 정상 응답으로 둔다. 독립 검사기는 장애 없는 `/admin/channels/{ch}/inventory`를 쓴다.
     */
    @GetMapping("/channels/{channel}/inventory")
    fun inventory(@PathVariable channel: String): ResponseEntity<List<InventoryEntry>> {
        val state = state(channel)
        val settings = faults.settings(channel)
        if (settings.latencyMs > 0) Thread.sleep(settings.latencyMs)
        return when (faults.decide(channel)) {
            Fault.FAIL -> ResponseEntity.internalServerError().build()
            Fault.REJECT -> ResponseEntity.badRequest().build()
            Fault.TIMEOUT -> {
                Thread.sleep(settings.timeoutDelayMs)
                ResponseEntity.status(HttpStatus.GATEWAY_TIMEOUT).build()
            }
            else -> ResponseEntity.ok(state.inventory())
        }
    }

    @GetMapping("/channels/{channel}/inventory/{roomTypeId}/{date}")
    fun inventory(@PathVariable channel: String, @PathVariable roomTypeId: String, @PathVariable date: String): InventoryEntry =
        state(channel).inventory(roomTypeId, date) ?: throw ResponseStatusException(HttpStatus.NOT_FOUND)

    @GetMapping("/channels/{channel}/reservations/{reservationId}")
    fun reservation(@PathVariable channel: String, @PathVariable reservationId: String): ReservationEntry =
        state(channel).reservation(reservationId) ?: throw ResponseStatusException(HttpStatus.NOT_FOUND)

    /**
     * 장애 주입 (구현 명세 5.2). 본문 검증(400)은 장애 판정보다 먼저 한다.
     * - FAIL: 즉시 500, 적용 안 함 / TIMEOUT: 지연 후 504, 적용 안 함
     * - RESPONSE_LOSS: 적용한 뒤 응답만 늦춘다 → 호출 측은 타임아웃 ("처리는 됐는데 응답 유실")
     * - DELAYED_APPLY: 지금은 500, 지연 뒤 같은 명령을 적용 시도 → 늦게 도착한 오래된 명령 (순서 역전)
     * - REJECT: 400 계약 오류 (core는 재시도 없이 DLQ로 보낸다)
     */
    private fun withFaults(channel: String, apply: () -> ApplyResponse): ResponseEntity<ApplyResponse> {
        val settings = faults.settings(channel)
        if (settings.latencyMs > 0) Thread.sleep(settings.latencyMs)
        return when (faults.decide(channel)) {
            Fault.NONE -> respond(apply())
            Fault.FAIL -> ResponseEntity.internalServerError().build()
            Fault.REJECT -> ResponseEntity.badRequest().build()
            Fault.TIMEOUT -> {
                Thread.sleep(settings.timeoutDelayMs)
                ResponseEntity.status(HttpStatus.GATEWAY_TIMEOUT).build()
            }
            Fault.RESPONSE_LOSS -> {
                val response = apply()
                Thread.sleep(settings.lossDelayMs)
                respond(response)
            }
            Fault.DELAYED_APPLY -> {
                faults.later(settings.applyDelayMs) { apply() }
                ResponseEntity.internalServerError().build()
            }
        }
    }

    private fun state(channel: String) =
        store.channel(channel) ?: throw ResponseStatusException(HttpStatus.NOT_FOUND, "알 수 없는 채널: $channel")

    private fun validate(commandId: String, version: Long) {
        require(commandId.isNotBlank(), "commandId가 필요합니다")
        require(version >= 0, "version은 0 이상이어야 합니다")
    }

    private fun require(condition: Boolean, message: String) {
        if (!condition) throw ResponseStatusException(HttpStatus.BAD_REQUEST, message)
    }

    private fun respond(response: ApplyResponse): ResponseEntity<ApplyResponse> =
        ResponseEntity.status(if (response.result == ApplyResult.STALE) HttpStatus.CONFLICT else HttpStatus.OK).body(response)

    companion object {
        private val DATE = Regex("""\d{4}-\d{2}-\d{2}""")
    }
}
