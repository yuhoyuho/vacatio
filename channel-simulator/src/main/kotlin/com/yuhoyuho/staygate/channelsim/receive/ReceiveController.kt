package com.yuhoyuho.staygate.channelsim.receive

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
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ResponseStatusException

/**
 * 유형 1 수신 계약 (구현 명세 5.1). core → 채널 명령을 받고, 대사·검사기에 노출 상태를 보여준다.
 * 200 APPLIED / 409 STALE / 404 알 수 없는 채널·없는 리소스 / 400 본문 오류 (core는 400을 계약 오류로 보고 DLQ로 보낸다)
 */
@RestController
class ReceiveController(private val store: ChannelStore) {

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
        return respond(state.applyInventory(roomTypeId, date, command))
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
        return respond(state.applyReservation(reservationId, command))
    }

    @GetMapping("/channels/{channel}/inventory")
    fun inventory(@PathVariable channel: String): List<InventoryEntry> = state(channel).inventory()

    @GetMapping("/channels/{channel}/inventory/{roomTypeId}/{date}")
    fun inventory(@PathVariable channel: String, @PathVariable roomTypeId: String, @PathVariable date: String): InventoryEntry =
        state(channel).inventory(roomTypeId, date) ?: throw ResponseStatusException(HttpStatus.NOT_FOUND)

    @GetMapping("/channels/{channel}/reservations/{reservationId}")
    fun reservation(@PathVariable channel: String, @PathVariable reservationId: String): ReservationEntry =
        state(channel).reservation(reservationId) ?: throw ResponseStatusException(HttpStatus.NOT_FOUND)

    @GetMapping("/admin/stats")
    fun stats(): Map<String, ChannelStats> = store.stats()

    @PostMapping("/admin/reset")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun reset() = store.reset()

    private fun state(channel: String) =
        store.channel(channel) ?: throw ResponseStatusException(HttpStatus.NOT_FOUND, "알 수 없는 채널: $channel")

    private fun validate(commandId: String, version: Long) {
        require(commandId.isNotBlank(), "commandId가 필요합니다")
        require(version >= 1, "version은 1 이상이어야 합니다")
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
