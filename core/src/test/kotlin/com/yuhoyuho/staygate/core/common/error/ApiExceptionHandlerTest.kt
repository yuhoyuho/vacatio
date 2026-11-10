package com.yuhoyuho.staygate.core.common.error

import org.junit.jupiter.api.Test
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RestController

class ApiExceptionHandlerTest {

    @RestController
    class ThrowingController {
        @GetMapping("/throw/{code}")
        fun fail(@PathVariable code: ErrorCode): Nothing = throw StayGateException(code, "detail of $code")
    }

    private val mockMvc = MockMvcBuilders.standaloneSetup(ThrowingController())
        .setControllerAdvice(ApiExceptionHandler())
        .build()

    @Test
    fun `업무 오류는 ProblemDetail과 code 속성으로 응답한다`() {
        mockMvc.get("/throw/SOLD_OUT").andExpect {
            status { isConflict() }
            content { contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON) }
            jsonPath("$.code") { value("SOLD_OUT") }
            jsonPath("$.status") { value(409) }
            jsonPath("$.detail") { value("detail of SOLD_OUT") }
        }
    }

    @Test
    fun `재시도 소진은 503과 Retry-After 헤더로 응답한다`() {
        mockMvc.get("/throw/RETRY_LATER").andExpect {
            status { isServiceUnavailable() }
            header { string("Retry-After", "1") }
            jsonPath("$.code") { value("RETRY_LATER") }
        }
    }

    @Test
    fun `오류 코드마다 정해진 HTTP 상태로 응답한다`() {
        mapOf(
            ErrorCode.QUOTE_MISMATCH to 422,
            ErrorCode.QUOTE_EXPIRED to 409,
            ErrorCode.QUOTE_NOT_FOUND to 404,
            ErrorCode.IDEMPOTENCY_KEY_REUSED to 422,
            ErrorCode.IDEMPOTENCY_KEY_REQUIRED to 400,
            ErrorCode.HOLD_EXPIRED to 409,
            ErrorCode.INVALID_TRANSITION to 409,
        ).forEach { (code, status) ->
            mockMvc.get("/throw/$code").andExpect {
                status { isEqualTo(status) }
                jsonPath("$.code") { value(code.name) }
            }
        }
    }
}
