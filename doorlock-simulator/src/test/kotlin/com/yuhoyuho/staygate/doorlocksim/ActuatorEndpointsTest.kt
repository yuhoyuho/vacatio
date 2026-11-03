package com.yuhoyuho.staygate.doorlocksim

import org.hamcrest.Matchers.containsString
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.micrometer.metrics.test.autoconfigure.AutoConfigureMetrics
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get

@SpringBootTest
@AutoConfigureMockMvc
@AutoConfigureMetrics // 테스트에서는 지표 내보내기(Prometheus)가 기본으로 꺼져 있다
class ActuatorEndpointsTest(@Autowired private val mockMvc: MockMvc) {

    @Test
    fun `health는 UP을 반환한다`() {
        mockMvc.get("/actuator/health").andExpect {
            status { isOk() }
            jsonPath("$.status") { value("UP") }
        }
    }

    @Test
    fun `prometheus 지표를 애플리케이션 태그와 함께 노출한다`() {
        mockMvc.get("/actuator/prometheus").andExpect {
            status { isOk() }
            content { string(containsString("application=\"staygate-doorlock-simulator\"")) }
        }
    }
}
