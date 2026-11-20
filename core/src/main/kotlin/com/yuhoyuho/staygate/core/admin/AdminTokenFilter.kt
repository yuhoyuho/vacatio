package com.yuhoyuho.staygate.core.admin

import com.yuhoyuho.staygate.core.common.error.ErrorCode
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.http.MediaType
import org.springframework.http.ProblemDetail
import org.springframework.stereotype.Component
import org.springframework.web.filter.OncePerRequestFilter
import tools.jackson.databind.json.JsonMapper
import java.security.MessageDigest

/**
 * 운영자 API 인증 (ADR 0012-10): `/admin` 아래 요청은 `X-Admin-Token`이 설정값(`staygate.admin.token`)과 같아야 한다.
 * 개발용 기본값을 두고 실험·배포는 환경변수 `STAYGATE_ADMIN_TOKEN`으로 덮는다. 권한 체계는 범위 밖이다.
 * 필터는 DispatcherServlet 밖이라 예외 처리기를 거치지 않는다 → 같은 ProblemDetail 형식을 직접 쓴다. 로그에 토큰 원문을 남기지 않는다.
 */
@Component
class AdminTokenFilter(
    @Value("\${staygate.admin.token:dev-only-admin-token}") token: String,
    private val json: JsonMapper,
) : OncePerRequestFilter() {

    private val expected = token.toByteArray(Charsets.UTF_8)

    init {
        require(token.isNotBlank()) { "staygate.admin.token이 비어 있습니다" }
    }

    override fun shouldNotFilter(request: HttpServletRequest): Boolean {
        val uri = request.requestURI
        return !(uri == PREFIX || uri.startsWith("$PREFIX/"))
    }

    override fun doFilterInternal(request: HttpServletRequest, response: HttpServletResponse, chain: FilterChain) {
        val given = request.getHeader(HEADER)?.toByteArray(Charsets.UTF_8)
        // 상수 시간 비교 (앞에서부터 맞는 글자 수가 응답 시간으로 새지 않게)
        if (given != null && MessageDigest.isEqual(given, expected)) {
            chain.doFilter(request, response)
            return
        }
        log.warn("운영자 API 인증 실패 method={} uri={} tokenPresent={}", request.method, request.requestURI, given != null)
        val problem = ProblemDetail.forStatusAndDetail(ErrorCode.ADMIN_UNAUTHORIZED.status, "운영자 토큰이 없거나 맞지 않습니다").apply {
            title = ErrorCode.ADMIN_UNAUTHORIZED.name
            setProperty("code", ErrorCode.ADMIN_UNAUTHORIZED.name)
        }
        response.status = ErrorCode.ADMIN_UNAUTHORIZED.status.value()
        response.contentType = MediaType.APPLICATION_PROBLEM_JSON_VALUE
        response.characterEncoding = Charsets.UTF_8.name()
        response.writer.write(json.writeValueAsString(problem))
    }

    companion object {
        const val HEADER = "X-Admin-Token"
        private const val PREFIX = "/admin"
        private val log = LoggerFactory.getLogger(AdminTokenFilter::class.java)
    }
}
