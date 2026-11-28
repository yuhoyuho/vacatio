package com.yuhoyuho.staygate.core.admin

import com.yuhoyuho.staygate.core.inventory.InventoryDay
import com.yuhoyuho.staygate.core.pricing.PricingRunner
import com.yuhoyuho.staygate.core.support.AdminApi
import com.yuhoyuho.staygate.core.support.Fixtures
import com.yuhoyuho.staygate.core.support.IntegrationTest
import com.yuhoyuho.staygate.core.support.IntegrationTestBase
import org.junit.jupiter.api.Test
import org.springframework.batch.core.BatchStatus
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.data.mongodb.core.query.Query
import org.springframework.data.mongodb.core.query.Update
import org.springframework.test.web.servlet.MockMvc
import java.time.LocalDate

/** 운영자 가격 배치 실행·조회 (ADR 0014 P-7): 비동기 202, 같은 실행 키는 409, 목록은 최신순. */
@IntegrationTest
@AutoConfigureMockMvc
class PricingAdminTest(
    @Autowired private val mockMvc: MockMvc,
    @Autowired private val runner: PricingRunner,
    @Autowired private val fx: Fixtures,
) : IntegrationTestBase() {

    private val admin by lazy { AdminApi(mockMvc) }
    private val body = """{"runDate":"2026-12-24","trigger":"ops-1","horizonDays":1}"""

    private fun awaitCompleted(runKey: String) {
        val deadline = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < deadline) {
            if (runner.recent(10).any { it.runKey == runKey && it.status == BatchStatus.COMPLETED }) return
            Thread.sleep(50)
        }
        error("10초 안에 끝나지 않았습니다 runKey=$runKey")
    }

    @Test
    fun `운영자가 가격 배치를 실행하면 202로 받고 끝난 뒤 같은 실행 키는 409다`() {
        fx.room("rt", LocalDate.of(2026, 12, 24), days = 1, total = 10)
        mongoTemplate.updateMulti(Query(), Update().set("confirmed", 9), InventoryDay::class.java)

        admin.post("/admin/pricing-runs", body).andExpect {
            status { isAccepted() }
            jsonPath("$.runKey") { value("2026-12-24#ops-1") }
        }
        awaitCompleted("2026-12-24#ops-1")

        admin.post("/admin/pricing-runs", body).andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("PRICING_RUN_ALREADY_COMPLETED") }
        }
        admin.get("/admin/pricing-runs?limit=5").andExpect {
            status { isOk() }
            jsonPath("$.items[0].runKey") { value("2026-12-24#ops-1") }
            jsonPath("$.items[0].status") { value("COMPLETED") }
            jsonPath("$.items[0].writeCount") { value(1) }
        }
    }

    @Test
    fun `잘못된 trigger나 기간은 INVALID_REQUEST다`() {
        admin.post("/admin/pricing-runs", """{"runDate":"2026-12-24","trigger":"a#b"}""").andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value("INVALID_REQUEST") }
        }
        admin.post("/admin/pricing-runs", """{"runDate":"2026-12-24","horizonDays":0}""").andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value("INVALID_REQUEST") }
        }
    }

    @Test
    fun `토큰이 없으면 401이다`() {
        AdminApi(mockMvc, token = null).post("/admin/pricing-runs", body).andExpect { status { isUnauthorized() } }
    }
}
