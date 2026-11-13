package com.yuhoyuho.staygate.channelsim

import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.runApplication

/**
 * 가짜 OTA 8개 (PLAN 5.7, ADR 0004). 상태는 메모리에만 둔다 → 재시작 = 채널 상태 유실 시나리오 (ADR 0008-4).
 * 모든 계약은 가상이며 실제 업체 API를 재현하지 않는다.
 */
@SpringBootApplication
class ChannelSimulatorApplication {
    companion object {
        /**
         * 설정 파일 이름 `channel-simulator.yml`. core 테스트가 시뮬레이터를 같은 JVM에 띄우면(ADR 0008-5)
         * 두 앱의 `application.yml`이 클래스패스에서 겹치므로 이름을 분리한다.
         */
        const val CONFIG_NAME = "channel-simulator"
    }
}

fun main(args: Array<String>) {
    runApplication<ChannelSimulatorApplication>(*args) {
        setDefaultProperties(mapOf("spring.config.name" to ChannelSimulatorApplication.CONFIG_NAME))
    }
}
