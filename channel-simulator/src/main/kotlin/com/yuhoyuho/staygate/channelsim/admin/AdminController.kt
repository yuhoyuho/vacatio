package com.yuhoyuho.staygate.channelsim.admin

import com.yuhoyuho.staygate.channelsim.client.CoreClient
import com.yuhoyuho.staygate.channelsim.modelb.ModelBChannel
import com.yuhoyuho.staygate.channelsim.fault.FaultInjector
import com.yuhoyuho.staygate.channelsim.receive.ChannelStore
import com.yuhoyuho.staygate.contracts.channel.Channels
import com.yuhoyuho.staygate.contracts.channel.InventoryEntry
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.server.ResponseStatusException
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController

/** 채널 하나의 수신·장애 통계. `duplicateApplies`가 0이 아니면 같은 (리소스, 버전)을 두 번 적용한 것이다(버그). */
data class ChannelReport(
    val applied: Long,
    val replayed: Long,
    val stale: Long,
    val duplicateApplies: Long,
    val faults: Map<String, Long>,
)

@RestController
class AdminController(private val store: ChannelStore, private val faults: FaultInjector, private val modelB: ModelBChannel) {

    @GetMapping("/admin/stats")
    fun stats(): Map<String, ChannelReport> = Channels.ALL.associateWith { channel ->
        val s = store.channel(channel)!!.stats()
        ChannelReport(s.applied, s.replayed, s.stale, s.duplicateApplies, faults.counts(channel).mapKeys { it.key.name })
    }

    /** 장애 없이 읽는 실제 노출 재고. 독립 검사기의 채널 수렴 판정용 (ADR 0008-10). */
    @GetMapping("/admin/channels/{channel}/inventory")
    fun inventory(@PathVariable channel: String): List<InventoryEntry> =
        (store.channel(channel) ?: throw ResponseStatusException(HttpStatus.NOT_FOUND, "알 수 없는 채널: $channel")).inventory()

    /** 채널 상태·통계 초기화 = 시뮬레이터 재시작과 같은 효과 (ADR 0008-4). 장애 설정은 그대로 둔다 (`DELETE /admin/faults`). */
    @PostMapping("/admin/reset")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun reset() {
        store.reset()
        modelB.reset()
        faults.resetCounts()
    }
}

data class CoreAddress(val baseUrl: String)

/** core 주소 변경 (core 통합 테스트가 랜덤 포트의 core를 가리키게 할 때만 쓴다). */
@RestController
class CoreAddressController(private val core: CoreClient) {

    @PutMapping("/admin/core")
    fun redirect(@RequestBody address: CoreAddress): CoreAddress {
        // 서명된 채널 요청이 가는 곳이다 → 같은 PC의 core만 허용한다 (테스트가 랜덤 포트의 core를 가리킬 때만 쓴다, 코드 리뷰)
        val host = runCatching { java.net.URI(address.baseUrl) }.getOrNull()?.takeIf { it.scheme == "http" || it.scheme == "https" }?.host
        require(host == "localhost" || host == "127.0.0.1") { "baseUrl은 localhost의 http(s) 주소여야 합니다" }
        core.redirect(address.baseUrl)
        return CoreAddress(core.baseUrl)
    }
}
