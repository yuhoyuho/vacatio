package com.yuhoyuho.staygate.core.quote

import com.yuhoyuho.staygate.core.support.IntegrationTest
import com.yuhoyuho.staygate.core.support.IntegrationTestBase
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.post
import java.time.LocalDate

@IntegrationTest
@AutoConfigureMockMvc
class QuoteControllerTest(
    @Autowired private val mockMvc: MockMvc,
    @Autowired private val rates: RateOperations,
) : IntegrationTestBase() {

    @Test
    fun `POST quotes는 201과 견적 본문을 돌려준다`() {
        rates.seed("deluxe", LocalDate.of(2026, 12, 24), 100_000)
        rates.seed("deluxe", LocalDate.of(2026, 12, 25), 120_000)

        mockMvc.post("/quotes") {
            contentType = MediaType.APPLICATION_JSON
            content = """{"roomTypeId":"deluxe","checkIn":"2026-12-24","checkOut":"2026-12-26"}"""
        }.andExpect {
            status { isCreated() }
            jsonPath("$.quoteId") { isNotEmpty() }
            jsonPath("$.total") { value(220_000) }
            jsonPath("$.quantity") { value(1) }
            jsonPath("$.nightlyPrices.length()") { value(2) }
            jsonPath("$.nightlyPrices[0].date") { value("2026-12-24") }
            jsonPath("$.expiresAt") { value("2026-12-01T03:15:00Z") }
        }
    }

    @Test
    fun `수량이 1이 아니면 422 QUANTITY_NOT_SUPPORTED다`() {
        mockMvc.post("/quotes") {
            contentType = MediaType.APPLICATION_JSON
            content = """{"roomTypeId":"deluxe","checkIn":"2026-12-24","checkOut":"2026-12-26","quantity":2}"""
        }.andExpect {
            status { isEqualTo(422) }
            jsonPath("$.code") { value("QUANTITY_NOT_SUPPORTED") }
        }
    }

    @Test
    fun `필수 필드가 없으면 400이다`() {
        mockMvc.post("/quotes") {
            contentType = MediaType.APPLICATION_JSON
            content = """{"roomTypeId":"deluxe"}"""
        }.andExpect {
            status { isBadRequest() }
        }
    }
}
