package com.yuhoyuho.staygate.core.common.error

/** 업무 오류. ApiExceptionHandler가 한 곳에서 ProblemDetail로 바꾼다. */
class StayGateException(
    val code: ErrorCode,
    message: String = code.name,
    cause: Throwable? = null,
) : RuntimeException(message, cause)
