package com.yuhoyuho.staygate.core.delivery

import com.yuhoyuho.staygate.contracts.doorlock.DoorlockApiPaths
import com.yuhoyuho.staygate.core.channel.ChannelProperties
import com.yuhoyuho.staygate.core.doorlock.DoorlockProperties
import org.springframework.stereotype.Component

/** 전달 대상 = 설정된 채널 + 도어락(켜져 있으면). 워커·게이지가 대상마다 실행기·지표를 만든다 (ADR 0013-8). */
@Component
class DeliveryDestinations(channels: ChannelProperties, doorlock: DoorlockProperties) {
    val names: List<String> = channels.names + listOfNotNull(DoorlockApiPaths.DESTINATION.takeIf { doorlock.enabled })
}
