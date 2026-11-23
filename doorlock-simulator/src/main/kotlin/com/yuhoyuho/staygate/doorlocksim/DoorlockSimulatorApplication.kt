package com.yuhoyuho.staygate.doorlocksim

import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.runApplication

/**
 * 가짜 도어락 게이트웨이 (PLAN 5.5, ADR 0004·0013). 권한 상태는 메모리에만 둔다 → 재시작 = 도어락 상태 유실 시나리오.
 * 모든 계약은 가상이며 실제 업체 API를 재현하지 않는다.
 */
@SpringBootApplication
class DoorlockSimulatorApplication {
    companion object {
        /** 설정 파일 이름 `doorlock-simulator.yml`. core 테스트가 같은 JVM에 띄울 때 `application.yml`이 겹치지 않게 한다 (ADR 0008-5와 같은 이유). */
        const val CONFIG_NAME = "doorlock-simulator"
    }
}

fun main(args: Array<String>) {
    runApplication<DoorlockSimulatorApplication>(*args) {
        setDefaultProperties(mapOf("spring.config.name" to DoorlockSimulatorApplication.CONFIG_NAME))
    }
}
