package com.yuhoyuho.staygate.core

import org.hamcrest.Matchers.containsString
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.micrometer.metrics.test.autoconfigure.AutoConfigureMetrics
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get

/**
 * 인프라(Mongo·Redis) 없이 확인할 수 있는 범위만 검증한다.
 * 전체 health는 Mongo·Redis 상태를 포함하므로, 여기서는 liveness 그룹만 본다.
 * 실제 Mongo 연동 검증은 Testcontainers 테스트(B2)가 맡는다.
 */
@SpringBootTest(properties = ["staygate.mongo.schema-init=false"]) // 시작 시 인덱스 생성은 Mongo가 필요하다
@AutoConfigureMockMvc
@AutoConfigureMetrics // 테스트에서는 지표 내보내기(Prometheus)가 기본으로 꺼져 있다
class ActuatorEndpointsTest(@Autowired private val mockMvc: MockMvc) {

    @Test
    fun `liveness는 인프라 없이도 UP을 반환한다`() {
        mockMvc.get("/actuator/health/liveness").andExpect {
            status { isOk() }
            jsonPath("$.status") { value("UP") }
        }
    }

    @Test
    fun `prometheus 지표를 애플리케이션 태그와 함께 노출한다`() {
        mockMvc.get("/actuator/prometheus").andExpect {
            status { isOk() }
            content { string(containsString("application=\"staygate-core\"")) }
        }
    }
}
