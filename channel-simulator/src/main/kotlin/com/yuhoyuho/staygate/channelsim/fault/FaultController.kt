package com.yuhoyuho.staygate.channelsim.fault

import com.yuhoyuho.staygate.contracts.channel.Channels
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ResponseStatusException

data class SeedRequest(val seed: Long)

/** 실험 중 장애 파라미터를 바꾸는 런타임 관리 API (PLAN 4절 `/admin/faults`, 구현 명세 5.2). */
@RestController
@RequestMapping("/admin/faults")
class FaultController(private val faults: FaultInjector) {

    @GetMapping
    fun all(): Map<String, FaultSettings> = faults.all()

    /** [channel]은 채널 이름 또는 `*`(전체). */
    @PutMapping("/{channel}")
    fun set(@PathVariable channel: String, @RequestBody settings: FaultSettings): FaultSettings {
        if (channel != FaultInjector.ALL && !Channels.isKnown(channel)) {
            throw ResponseStatusException(HttpStatus.NOT_FOUND, "알 수 없는 채널: $channel")
        }
        settings.validationError()?.let { throw ResponseStatusException(HttpStatus.BAD_REQUEST, it) }
        faults.set(channel, settings)
        return settings
    }

    @PutMapping("/seed")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun seed(@RequestBody request: SeedRequest) = faults.reseed(request.seed)

    @DeleteMapping
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun clear() = faults.clear()
}
