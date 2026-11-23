package com.yuhoyuho.staygate.core.admin

import com.yuhoyuho.staygate.core.support.AdminApi
import com.yuhoyuho.staygate.core.support.IntegrationTest
import com.yuhoyuho.staygate.core.support.IntegrationTestBase
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import java.net.URI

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
    fun `경로 파라미터나 인코딩으로 경로를 바꿔도 토큰 검사를 건너뛰지 못한다`() {
        // Spring MVC는 ';' 경로 파라미터를 떼고 세그먼트를 디코딩해 매칭한다 → 필터도 같은 경로로 판정해야 한다 (코드 리뷰)
        // 문자열 경로는 MockMvc가 URI 템플릿으로 다시 인코딩한다(% → %25) → 받은 그대로의 URI로 보낸다
        listOf("/admin;x=1/review-queue", "/%61dmin/review-queue", "/admin/review-queue;jsessionid=1").forEach { path ->
            mockMvc.get(URI(path)).andExpect {
                status { isUnauthorized() }
                jsonPath("$.code") { value("ADMIN_UNAUTHORIZED") }
            }
        }
        // 대조군: 필터가 없었다면 이 경로들이 같은 컨트롤러에 닿는다 (토큰을 붙이면 200)
        mockMvc.get(URI("/%61dmin/review-queue")) { header(AdminApi.HEADER, AdminApi.DEV_TOKEN) }.andExpect { status { isOk() } }
        mockMvc.get(URI("/admin;x=1/review-queue")) { header(AdminApi.HEADER, AdminApi.DEV_TOKEN) }.andExpect { status { isOk() } }
    }

    @Test
    fun `수동 대사는 대상을 정확히 받고 모르는 대상은 400으로 거절한다`() {
        // 오타가 조용히 채널 대사로 바뀌지 않게 한다 (코드 리뷰)
        AdminApi(mockMvc).post("/admin/reconciliation-runs?target=doorLock").andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value("INVALID_REQUEST") }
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
