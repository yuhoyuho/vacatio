package com.yuhoyuho.staygate.core.reservation

import com.yuhoyuho.staygate.core.support.Fixtures
import com.yuhoyuho.staygate.core.support.IntegrationTest
import com.yuhoyuho.staygate.core.support.IntegrationTestBase
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import java.time.LocalDate

@IntegrationTest
@AutoConfigureMockMvc
class HoldControllerTest(
    @Autowired private val mockMvc: MockMvc,
    @Autowired private val fx: Fixtures,
) : IntegrationTestBase() {

    private val checkIn = LocalDate.of(2026, 12, 24)

    private fun postHold(quoteId: String, clientId: String? = "c1", key: String? = "k1") = mockMvc.post("/reservations/holds") {
        contentType = MediaType.APPLICATION_JSON
        clientId?.let { header("X-Client-Id", it) }
        key?.let { header("Idempotency-Key", it) }
        content = """{"quoteId":"$quoteId"}"""
    }

    @Test
    fun `HOLD는 201과 예약 본문을 돌려주고 GET으로 다시 조회된다`() {
        fx.room("deluxe", checkIn, days = 2, total = 5, price = 100_000)
        val quote = fx.quote("deluxe", checkIn, checkIn.plusDays(2))

        val body = postHold(quote.quoteId).andExpect {
            status { isCreated() }
            jsonPath("$.status") { value("HOLD") }
            jsonPath("$.version") { value(1) }
            jsonPath("$.priceSnapshot.total") { value(200_000) }
            jsonPath("$.expiresAt") { value("2026-12-01T03:10:00Z") }
        }.andReturn().response.contentAsString
        val reservationId = Regex(""""reservationId":"([^"]+)"""").find(body)!!.groupValues[1]

        mockMvc.get("/reservations/$reservationId").andExpect {
            status { isOk() }
            jsonPath("$.reservationId") { value(reservationId) }
            jsonPath("$.status") { value("HOLD") }
        }
    }

    @Test
    fun `X-Client-Id나 Idempotency-Key가 없으면 400 IDEMPOTENCY_KEY_REQUIRED다`() {
        postHold("q", clientId = null).andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value("IDEMPOTENCY_KEY_REQUIRED") }
        }
        postHold("q", key = null).andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value("IDEMPOTENCY_KEY_REQUIRED") }
        }
    }

    @Test
    fun `매진이면 409 SOLD_OUT이다`() {
        fx.room("deluxe", checkIn, days = 1, total = 0)
        val quote = fx.quote("deluxe", checkIn, checkIn.plusDays(1))

        postHold(quote.quoteId).andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("SOLD_OUT") }
        }
    }

    @Test
    fun `확정과 취소는 200과 바뀐 상태를 돌려주고 취소된 예약 확정은 409 INVALID_TRANSITION이다`() {
        fx.room("deluxe", checkIn, days = 1, total = 5)
        val quote = fx.quote("deluxe", checkIn, checkIn.plusDays(1))
        val body = postHold(quote.quoteId).andReturn().response.contentAsString
        val id = Regex(""""reservationId":"([^"]+)"""").find(body)!!.groupValues[1]

        mockMvc.post("/reservations/$id/confirm").andExpect {
            status { isOk() }
            jsonPath("$.status") { value("CONFIRMED") }
            jsonPath("$.version") { value(2) }
        }
        mockMvc.post("/reservations/$id/cancel").andExpect {
            status { isOk() }
            jsonPath("$.status") { value("CANCELLED") }
        }
        mockMvc.post("/reservations/$id/confirm").andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("INVALID_TRANSITION") }
        }
    }

    @Test
    fun `없는 예약을 조회하면 404 RESERVATION_NOT_FOUND다`() {
        mockMvc.get("/reservations/nope").andExpect {
            status { isNotFound() }
            jsonPath("$.code") { value("RESERVATION_NOT_FOUND") }
        }
    }
}
