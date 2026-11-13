package com.yuhoyuho.staygate.contracts

import com.yuhoyuho.staygate.contracts.ChannelSignature.Verification
import org.assertj.core.api.Assertions.assertThat
import kotlin.test.Test

class ChannelSignatureTest {

    private val secret = "dev-only-naver-secret"
    private val body = """{"externalReservationId":"naver-1","quoteId":"q-1"}"""
    private val path = "/channel-api/naver/holds"
    private val signedAt = 1_800_000_000L

    private fun header() = ChannelSignature.sign(secret, "POST", path, body, signedAt)

    private fun verify(
        header: String? = header(),
        secret: String = this.secret,
        method: String = "POST",
        path: String = this.path,
        body: String = this.body,
        now: Long = signedAt,
    ) = ChannelSignature.verify(secret, header, method, path, body, now)

    @Test
    fun `서명 헤더는 t와 v1 두 부분으로 이루어진다`() {
        assertThat(header()).matches("t=1800000000,v1=[0-9a-f]{64}")
    }

    @Test
    fun `같은 비밀키로 서명한 요청은 통과한다`() {
        assertThat(verify()).isEqualTo(Verification.VALID)
    }

    @Test
    fun `본문을 1바이트만 바꿔도 서명이 맞지 않는다`() {
        assertThat(verify(body = body.replace("q-1", "q-2"))).isEqualTo(Verification.MISMATCH)
    }

    @Test
    fun `경로나 메서드가 다르면 서명이 맞지 않는다`() {
        // 같은 본문을 다른 채널 경로·다른 동작에 재사용하는 것을 막는다
        assertThat(verify(path = "/channel-api/agoda/holds")).isEqualTo(Verification.MISMATCH)
        assertThat(verify(method = "PUT")).isEqualTo(Verification.MISMATCH)
    }

    @Test
    fun `다른 채널의 비밀키로 서명하면 통과하지 못한다`() {
        assertThat(verify(secret = "dev-only-agoda-secret")).isEqualTo(Verification.MISMATCH)
    }

    @Test
    fun `서명 시각이 허용 범위 300초를 넘으면 만료로 거절한다`() {
        assertThat(verify(now = signedAt + 300)).isEqualTo(Verification.VALID)
        assertThat(verify(now = signedAt + 301)).isEqualTo(Verification.EXPIRED)
        assertThat(verify(now = signedAt - 301)).isEqualTo(Verification.EXPIRED)
    }

    @Test
    fun `헤더가 없거나 형식이 틀리면 형식 오류로 거절한다`() {
        listOf(null, "", "garbage", "t=abc,v1=00", "v1=00", "t=1800000000", "t=1800000000,v1=").forEach {
            assertThat(verify(header = it)).`as`(it.toString()).isEqualTo(Verification.MALFORMED)
        }
    }
}
