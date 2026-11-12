package com.yuhoyuho.staygate.channelsim.receive

import com.yuhoyuho.staygate.channelsim.SimulatorTest
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import org.springframework.test.web.servlet.put

/** 수신 계약 (구현 명세 5.1): 200 APPLIED / 409 STALE / 404 알 수 없는 채널 / 400 본문 오류, 조회·초기화. */
@SimulatorTest
@AutoConfigureMockMvc
class ReceiveControllerTest(@Autowired private val mockMvc: MockMvc) {

    @BeforeEach
    fun reset() {
        mockMvc.post("/admin/reset")
    }

    private fun putInventory(channel: String = "naver", body: String) =
        mockMvc.put("/channels/$channel/inventory/rt-1/2026-12-24") {
            contentType = MediaType.APPLICATION_JSON
            content = body
        }

    @Test
    fun `새 버전의 재고 명령은 200 APPLIED와 반영 버전을 돌려준다`() {
        putInventory(body = """{"commandId":"c5","available":7,"version":5}""").andExpect {
            status { isOk() }
            jsonPath("$.result") { value("APPLIED") }
            jsonPath("$.appliedVersion") { value(5) }
            jsonPath("$.replayed") { value(false) }
        }
    }

    @Test
    fun `오래된 버전의 재고 명령은 409 STALE과 현재 반영 버전을 돌려준다`() {
        putInventory(body = """{"commandId":"c5","available":7,"version":5}""")

        putInventory(body = """{"commandId":"c3","available":9,"version":3}""").andExpect {
            status { isConflict() }
            jsonPath("$.result") { value("STALE") }
            jsonPath("$.appliedVersion") { value(5) }
        }
    }

    @Test
    fun `알 수 없는 채널은 404다`() {
        putInventory(channel = "unknown", body = """{"commandId":"c1","available":1,"version":1}""").andExpect {
            status { isNotFound() }
        }
    }

    @Test
    fun `버전이 1 미만이거나 재고가 음수이거나 commandId가 비면 400이다`() {
        listOf(
            """{"commandId":"c1","available":1,"version":0}""",
            """{"commandId":"c1","available":-1,"version":1}""",
            """{"commandId":"","available":1,"version":1}""",
        ).forEach { putInventory(body = it).andExpect { status { isBadRequest() } } }
    }

    @Test
    fun `노출 재고 전체를 조회할 수 있다`() {
        putInventory(body = """{"commandId":"c5","available":7,"version":5}""")

        mockMvc.get("/channels/naver/inventory").andExpect {
            status { isOk() }
            jsonPath("$.length()") { value(1) }
            jsonPath("$[0].roomTypeId") { value("rt-1") }
            jsonPath("$[0].date") { value("2026-12-24") }
            jsonPath("$[0].available") { value(7) }
            jsonPath("$[0].appliedVersion") { value(5) }
        }
        mockMvc.get("/channels/naver/inventory/rt-1/2026-12-24").andExpect { status { isOk() } }
        mockMvc.get("/channels/agoda/inventory/rt-1/2026-12-24").andExpect { status { isNotFound() } }
    }

    @Test
    fun `예약 상태 명령을 받고 조회할 수 있다`() {
        mockMvc.put("/channels/naver/reservations/r1") {
            contentType = MediaType.APPLICATION_JSON
            content = """{"commandId":"a2","externalReservationId":"naver-1","status":"CONFIRMED","version":2}"""
        }.andExpect { status { isOk() } }

        mockMvc.get("/channels/naver/reservations/r1").andExpect {
            status { isOk() }
            jsonPath("$.status") { value("CONFIRMED") }
            jsonPath("$.appliedVersion") { value(2) }
        }
    }

    @Test
    fun `초기화하면 채널 상태와 통계가 사라진다 (시뮬레이터 재시작 흉내)`() {
        putInventory(body = """{"commandId":"c5","available":7,"version":5}""")

        mockMvc.post("/admin/reset").andExpect { status { isNoContent() } }

        mockMvc.get("/channels/naver/inventory").andExpect { jsonPath("$.length()") { value(0) } }
        mockMvc.get("/admin/stats").andExpect {
            status { isOk() }
            jsonPath("$.naver.applied") { value(0) }
        }
    }
}
