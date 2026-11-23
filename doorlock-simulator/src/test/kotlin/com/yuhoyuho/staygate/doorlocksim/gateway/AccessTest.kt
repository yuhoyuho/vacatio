package com.yuhoyuho.staygate.doorlocksim.gateway

import com.yuhoyuho.staygate.doorlocksim.SimulatorTest
import com.yuhoyuho.staygate.doorlocksim.command
import com.yuhoyuho.staygate.doorlocksim.putCredential
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.post

/** 출입 판정 (PLAN 5.5): 권한이 ACTIVE이고 같은 도어락이며 `validFrom <= at < validUntil`일 때만 열린다. 유효기간 밖 출입 0. */
@SimulatorTest
@AutoConfigureMockMvc
class AccessTest(@Autowired private val mockMvc: MockMvc) {

    private val id = "res-1:room-101"

    @BeforeEach
    fun reset() {
        mockMvc.post("/admin/reset")
        mockMvc.putCredential(id, command(1, validFrom = "2027-01-04T06:00:00Z", validUntil = "2027-01-06T02:00:00Z"))
    }

    private fun access(at: String, deviceId: String = "dl-101", credentialId: String = id) =
        mockMvc.post("/doorlock/devices/$deviceId/access") {
            contentType = MediaType.APPLICATION_JSON
            content = """{"credentialId":"$credentialId","at":"$at"}"""
        }

    @Test
    fun `유효기간 안에서만 열리고 시작 전과 종료 시각부터는 열리지 않는다`() {
        access("2027-01-04T05:59:59Z").andExpect { jsonPath("$.granted") { value(false) }; jsonPath("$.reason") { value("OUTSIDE_WINDOW") } }
        access("2027-01-04T06:00:00Z").andExpect { jsonPath("$.granted") { value(true) } }
        access("2027-01-06T01:59:59Z").andExpect { jsonPath("$.granted") { value(true) } }
        access("2027-01-06T02:00:00Z").andExpect { jsonPath("$.granted") { value(false) }; jsonPath("$.reason") { value("OUTSIDE_WINDOW") } }
    }

    @Test
    fun `회수된 권한과 다른 도어락과 모르는 권한은 열리지 않는다`() {
        access("2027-01-05T00:00:00Z", deviceId = "dl-999").andExpect { jsonPath("$.reason") { value("WRONG_DEVICE") } }
        access("2027-01-05T00:00:00Z", credentialId = "nope").andExpect { jsonPath("$.reason") { value("UNKNOWN") } }

        mockMvc.putCredential(id, command(2, "REVOKED"))

        access("2027-01-05T00:00:00Z").andExpect { jsonPath("$.granted") { value(false) }; jsonPath("$.reason") { value("REVOKED") } }
    }
}
