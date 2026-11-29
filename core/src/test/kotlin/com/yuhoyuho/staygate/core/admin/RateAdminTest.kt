package com.yuhoyuho.staygate.core.admin

import com.yuhoyuho.staygate.core.quote.RateOperations
import com.yuhoyuho.staygate.core.quote.RateVersion
import com.yuhoyuho.staygate.core.support.AdminApi
import com.yuhoyuho.staygate.core.support.IntegrationTest
import com.yuhoyuho.staygate.core.support.IntegrationTestBase
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.data.mongodb.core.query.Query
import org.springframework.test.web.servlet.MockMvc
import java.time.LocalDate

/** 운영자 요금 변경 (ADR 0014 P-7): MANUAL 버전을 추가하고, 잘못된 요청은 버전을 만들지 않는다. */
@IntegrationTest
@AutoConfigureMockMvc
class RateAdminTest(
    @Autowired mockMvc: MockMvc,
    @Autowired private val rates: RateOperations,
) : IntegrationTestBase() {

    private val admin by lazy { AdminApi(mockMvc) }
    private val noToken by lazy { AdminApi(mockMvc, token = null) }

    @Test
    fun `운영자가 요금을 바꾸면 MANUAL 버전이 추가되고 201로 돌려준다`() {
        rates.seed("deluxe", LocalDate.of(2026, 12, 24), 100_000)

        admin.post("/admin/rate-versions", """{"roomTypeId":"deluxe","date":"2026-12-24","price":125000}""").andExpect {
            status { isCreated() }
            jsonPath("$.version") { value(2) }
            jsonPath("$.price") { value(125_000) }
            jsonPath("$.source") { value("MANUAL") }
            jsonPath("$.rateVersionId") { isString() }
        }
        assertThat(mongoTemplate.count(Query(), RateVersion::class.java)).isEqualTo(2)
    }

    @Test
    fun `기존 요금이 없는 날짜는 RATE_NOT_FOUND이고 0원 요금은 INVALID_REQUEST다`() {
        admin.post("/admin/rate-versions", """{"roomTypeId":"deluxe","date":"2026-12-24","price":125000}""").andExpect {
            status { isNotFound() }
            jsonPath("$.code") { value("RATE_NOT_FOUND") }
        }
        rates.seed("deluxe", LocalDate.of(2026, 12, 24), 100_000)
        admin.post("/admin/rate-versions", """{"roomTypeId":"deluxe","date":"2026-12-24","price":0}""").andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value("INVALID_REQUEST") }
        }
        assertThat(mongoTemplate.count(Query(), RateVersion::class.java)).isEqualTo(1)
    }

    @Test
    fun `토큰이 없으면 401이다`() {
        noToken.post("/admin/rate-versions", """{"roomTypeId":"deluxe","date":"2026-12-24","price":125000}""").andExpect {
            status { isUnauthorized() }
        }
    }
}
