package com.yuhoyuho.staygate.core.common.error

import org.springframework.http.HttpHeaders
import org.springframework.http.ProblemDetail
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestControllerAdvice

/** 업무 오류를 RFC 9457 ProblemDetail + `code` 속성으로 응답한다 (구현 명세 4절). */
@RestControllerAdvice
class ApiExceptionHandler {

    @ExceptionHandler(StayGateException::class)
    fun handle(e: StayGateException): ResponseEntity<ProblemDetail> {
        val problem = ProblemDetail.forStatusAndDetail(e.code.status, e.message).apply {
            title = e.code.name
            setProperty("code", e.code.name)
        }
        val response = ResponseEntity.status(e.code.status)
        if (e.code == ErrorCode.RETRY_LATER) response.header(HttpHeaders.RETRY_AFTER, RETRY_AFTER_SECONDS)
        return response.body(problem)
    }

    private companion object {
        const val RETRY_AFTER_SECONDS = "1"
    }
}
