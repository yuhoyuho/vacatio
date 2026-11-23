package com.yuhoyuho.staygate.doorlocksim.fault

import com.yuhoyuho.staygate.doorlocksim.SimulatorTest
import com.yuhoyuho.staygate.doorlocksim.command
import com.yuhoyuho.staygate.doorlocksim.putCredential
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.delete
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import org.springframework.test.web.servlet.put

/**
 * 장애 주입 (구현 명세 Q5, PLAN 6절 Phase 4): 실패·타임아웃·지연 적용(늦게 도착한 오래된 명령)·전면 장애.
 * 지연 적용은 `/admin/delayed/flush`로 지금 실행할 수 있다 → 테스트가 "v1이 v2 뒤에 도착"을 결정적으로 만든다.
 */
@SimulatorTest
@AutoConfigureMockMvc
class DoorlockFaultTest(@Autowired private val mockMvc: MockMvc) {

    private val id = "res-1:room-101"

    @BeforeEach
    fun reset() {
        mockMvc.delete("/admin/faults")
        mockMvc.post("/admin/reset")
    }

    private fun faults(json: String) = mockMvc.put("/admin/faults") {
        contentType = MediaType.APPLICATION_JSON
        content = json
    }

    @Test
    fun `전면 장애 중에는 명령과 조회가 모두 503이고 아무것도 적용하지 않는다`() {
        faults("""{"outage":true}""").andExpect { status { isOk() } }

        mockMvc.putCredential(id, command(1)).andExpect { status { isServiceUnavailable() } }
        mockMvc.get("/doorlock/credentials").andExpect { status { isServiceUnavailable() } }

        mockMvc.delete("/admin/faults")
        mockMvc.get("/doorlock/credentials").andExpect {
            status { isOk() }
            jsonPath("$.length()") { value(0) }
        }
    }

    @Test
    fun `실패 확률 1이면 500이고 적용하지 않는다`() {
        faults("""{"failureRate":1.0}""")

        mockMvc.putCredential(id, command(1)).andExpect { status { isInternalServerError() } }

        mockMvc.get("/admin/credentials").andExpect { jsonPath("$.length()") { value(0) } }
        mockMvc.get("/admin/stats").andExpect { jsonPath("$.faults.FAIL") { value(1) } }
    }

    @Test
    fun `지연 적용된 발급 v1이 회수 v2 뒤에 도착하면 STALE이고 권한은 회수 상태로 남는다`() {
        faults("""{"delayedApplyRate":1.0,"applyDelayMs":600000}""")
        mockMvc.putCredential(id, command(1)).andExpect { status { isInternalServerError() } } // 지금은 실패, 나중에 적용 시도
        mockMvc.delete("/admin/faults")
        mockMvc.putCredential(id, command(2, "REVOKED")).andExpect { jsonPath("$.result") { value("APPLIED") } }
        mockMvc.get("/admin/stats").andExpect { jsonPath("$.pendingDelayed") { value(1) } }

        mockMvc.post("/admin/delayed/flush").andExpect { status { isOk() } }

        mockMvc.get("/admin/credentials").andExpect {
            jsonPath("$[0].state") { value("REVOKED") }
            jsonPath("$[0].appliedVersion") { value(2) }
        }
        mockMvc.get("/admin/stats").andExpect {
            jsonPath("$.stale") { value(1) }
            jsonPath("$.resurrections") { value(0) }
            jsonPath("$.pendingDelayed") { value(0) }
        }
    }

    @Test
    fun `확률 합이 1을 넘거나 범위 밖이면 거절한다`() {
        faults("""{"failureRate":0.7,"timeoutRate":0.5}""").andExpect { status { isBadRequest() } }
        faults("""{"failureRate":-0.1}""").andExpect { status { isBadRequest() } }
    }
}
