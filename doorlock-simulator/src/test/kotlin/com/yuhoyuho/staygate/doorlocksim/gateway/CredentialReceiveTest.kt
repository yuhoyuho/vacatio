package com.yuhoyuho.staygate.doorlocksim.gateway

import com.yuhoyuho.staygate.doorlocksim.SimulatorTest
import com.yuhoyuho.staygate.doorlocksim.command
import com.yuhoyuho.staygate.doorlocksim.putCredential
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.delete
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post

/**
 * 권한 수신 계약 (ADR 0013-4, contracts DoorlockContracts). 권한마다 마지막 적용 버전을 두고 같거나 낮은 버전은 STALE(200)로 무시한다.
 * 회수가 먼저 와도 묘비를 남겨 늦게 온 발급 v1이 권한을 되살리지 못한다.
 */
@SimulatorTest
@AutoConfigureMockMvc
class CredentialReceiveTest(@Autowired private val mockMvc: MockMvc) {

    private val id = "res-1:room-101"

    @BeforeEach
    fun reset() {
        mockMvc.delete("/admin/faults")
        mockMvc.post("/admin/reset")
    }

    @Test
    fun `새 버전은 적용하고 같은 commandId 재전송은 처음 응답을 돌려준다`() {
        mockMvc.putCredential(id, command(1)).andExpect {
            status { isOk() }
            jsonPath("$.result") { value("APPLIED") }
            jsonPath("$.appliedVersion") { value(1) }
            jsonPath("$.replayed") { value(false) }
        }
        mockMvc.putCredential(id, command(1)).andExpect {
            status { isOk() }
            jsonPath("$.result") { value("APPLIED") }
            jsonPath("$.replayed") { value(true) }
        }
        mockMvc.get("/admin/stats").andExpect {
            jsonPath("$.applied") { value(1) }
            jsonPath("$.replayed") { value(1) }
        }
    }

    @Test
    fun `회수 v2가 발급 v1보다 먼저 오면 묘비를 남기고 늦게 온 v1은 STALE이라 되살아나지 않는다`() {
        mockMvc.putCredential(id, command(2, "REVOKED")).andExpect { jsonPath("$.result") { value("APPLIED") } }

        mockMvc.putCredential(id, command(1, "ACTIVE")).andExpect {
            status { isOk() }
            jsonPath("$.result") { value("STALE") }
            jsonPath("$.appliedVersion") { value(2) }
        }

        mockMvc.get("/admin/credentials").andExpect {
            jsonPath("$[0].credentialId") { value(id) }
            jsonPath("$[0].state") { value("REVOKED") }
            jsonPath("$[0].appliedVersion") { value(2) }
        }
        mockMvc.get("/admin/stats").andExpect {
            jsonPath("$.stale") { value(1) }
            jsonPath("$.resurrections") { value(0) }
        }
    }

    @Test
    fun `회수 뒤 더 높은 버전의 ACTIVE가 오면 적용하되 되살아난 권한으로 센다`() {
        // core는 이런 명령을 보내지 않는다 (ADR 0013-5). 보내면 버그이므로 검사기가 볼 수 있게 센다
        mockMvc.putCredential(id, command(1))
        mockMvc.putCredential(id, command(2, "REVOKED"))
        mockMvc.putCredential(id, command(3, "ACTIVE"))

        mockMvc.get("/admin/stats").andExpect { jsonPath("$.resurrections") { value(1) } }
    }

    @Test
    fun `서명이 없거나 틀리거나 본문이 잘못되면 적용하지 않는다`() {
        mockMvc.putCredential(id, command(1), signature = null).andExpect { status { isUnauthorized() } }
        mockMvc.putCredential(id, command(1), secret = "wrong").andExpect { status { isUnauthorized() } }
        mockMvc.putCredential(id, """{"commandId":"","deviceId":"dl-101","state":"ACTIVE","validFrom":"x","validUntil":"y","version":1}""")
            .andExpect { status { isBadRequest() } }

        mockMvc.get("/admin/credentials").andExpect { jsonPath("$.length()") { value(0) } }
    }

    @Test
    fun `초기화는 도어락 재시작처럼 모든 권한과 묘비를 잃는다`() {
        mockMvc.putCredential(id, command(2, "REVOKED"))

        mockMvc.post("/admin/reset")

        mockMvc.get("/admin/credentials").andExpect { jsonPath("$.length()") { value(0) } }
    }
}
