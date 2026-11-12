package com.yuhoyuho.staygate.contracts

import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.math.abs

/**
 * 유형 1 채널 → core 요청 서명 (PLAN 5.7 "HMAC 서명 웹훅", 구현 명세 6절).
 * - 헤더 `X-Channel-Signature: t={epochSeconds},v1={hex}`
 * - 서명 대상 `"{t}.{METHOD}.{path}.{body}"`를 채널 비밀키로 HmacSHA256
 * - 허용 시각 차 300초. 그 안의 재전송은 허용하고, 중복은 멱등성이 막는다.
 * 시각은 호출하는 쪽이 넘긴다 (주입된 Clock 사용, Instant.now() 직접 호출 금지).
 */
object ChannelSignature {
    const val HEADER = "X-Channel-Signature"
    const val TOLERANCE_SECONDS = 300L

    enum class Verification { VALID, MALFORMED, MISMATCH, EXPIRED }

    fun sign(secret: String, method: String, path: String, body: String, epochSeconds: Long): String =
        "t=$epochSeconds,v1=${mac(secret, epochSeconds, method, path, body)}"

    fun verify(
        secret: String,
        header: String?,
        method: String,
        path: String,
        body: String,
        nowEpochSeconds: Long,
    ): Verification {
        val parts = header?.split(',')?.mapNotNull { part ->
            part.split('=', limit = 2).takeIf { it.size == 2 }?.let { it[0].trim() to it[1].trim() }
        }?.toMap().orEmpty()
        val t = parts["t"]?.toLongOrNull()
        val v1 = parts["v1"]?.takeIf { it.matches(HEX_64) }
        if (t == null || v1 == null) return Verification.MALFORMED
        if (abs(nowEpochSeconds - t) > TOLERANCE_SECONDS) return Verification.EXPIRED

        val expected = mac(secret, t, method, path, body)
        // 상수 시간 비교 (앞에서부터 맞는 글자 수가 응답 시간으로 새지 않게)
        return if (MessageDigest.isEqual(expected.toByteArray(), v1.toByteArray())) Verification.VALID else Verification.MISMATCH
    }

    private fun mac(secret: String, t: Long, method: String, path: String, body: String): String {
        val mac = Mac.getInstance(ALGORITHM)
        mac.init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8), ALGORITHM))
        return mac.doFinal("$t.${method.uppercase()}.$path.$body".toByteArray(Charsets.UTF_8)).toHex()
    }

    private const val ALGORITHM = "HmacSHA256"
    private val HEX_64 = Regex("[0-9a-f]{64}")
}
