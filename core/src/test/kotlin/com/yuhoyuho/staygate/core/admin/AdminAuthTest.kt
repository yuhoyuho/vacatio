package com.yuhoyuho.staygate.core.admin

import com.yuhoyuho.staygate.core.support.AdminApi
import com.yuhoyuho.staygate.core.support.IntegrationTest
import com.yuhoyuho.staygate.core.support.IntegrationTestBase
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get

/** 운영자 API 인증 (ADR 0012-10): `/admin` 아래 전부 X-Admin-Token이 맞아야 한다. 공개 API·채널 API는 영향이 없다. */
@IntegrationTest
@AutoConfigureMockMvc
class AdminAuthTest(@Autowired private val mockMvc: MockMvc) : IntegrationTestBase() {

    private val paths = listOf(
        "/admin/review-queue",
        "/admin/deliveries?status=DLQ",
        "/admin/reconciliation-runs",
        "/admin/reservations/no-such/timeline",
    )

    @Test
    fun `토큰이 없거나 틀리면 모든 운영자 API가 401 ADMIN_UNAUTHORIZED다`() {
        listOf(AdminApi(mockMvc, token = null), AdminApi(mockMvc, token = "wrong-token")).forEach { admin ->
            paths.forEach { path ->
                admin.get(path).andExpect {
                    status { isUnauthorized() }
                    jsonPath("$.code") { value("ADMIN_UNAUTHORIZED") }
                }
            }
            admin.post("/admin/reconciliation-runs").andExpect { status { isUnauthorized() } }
        }
    }

    @Test
    fun `맞는 토큰이면 통과한다`() {
        val admin = AdminApi(mockMvc)
        admin.get("/admin/review-queue").andExpect { status { isOk() } }
        admin.get("/admin/deliveries?status=DLQ").andExpect { status { isOk() } }
        admin.get("/admin/reconciliation-runs").andExpect { status { isOk() } }
        admin.get("/admin/reservations/no-such/timeline").andExpect {
            status { isNotFound() }
            jsonPath("$.code") { value("RESERVATION_NOT_FOUND") }
        }
    }

    @Test
    fun `운영자 토큰은 공개 API에 필요 없다`() {
        mockMvc.get("/reservations/no-such").andExpect { status { isNotFound() } }
    }
}
