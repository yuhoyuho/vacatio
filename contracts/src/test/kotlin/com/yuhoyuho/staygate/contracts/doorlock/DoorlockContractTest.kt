package com.yuhoyuho.staygate.contracts.doorlock

import com.yuhoyuho.staygate.contracts.ChannelSignature
import com.yuhoyuho.staygate.contracts.ChannelSignature.Verification
import com.yuhoyuho.staygate.contracts.CommandIds
import com.yuhoyuho.staygate.contracts.channel.ResourceType
import org.assertj.core.api.Assertions.assertThat
import tools.jackson.module.kotlin.jacksonObjectMapper
import tools.jackson.module.kotlin.readValue
import kotlin.test.Test

/** 도어락 권한 계약 (ADR 0013-4). core와 도어락 시뮬레이터가 같은 JSON을 주고받는다. */
class DoorlockContractTest {

    private val mapper = jacksonObjectMapper()

    private val command = CredentialCommand(
        commandId = CommandIds.of(DoorlockApiPaths.DESTINATION, ResourceType.CREDENTIAL, "res-1:room-101", 2),
        deviceId = "dl-101",
        state = CredentialState.REVOKED,
        validFrom = "2027-01-04T06:00:00Z",
        validUntil = "2027-01-06T02:00:00Z",
        version = 2,
    )

    @Test
    fun `권한 명령은 JSON으로 보냈다가 읽어도 같은 값이다`() {
        val json = mapper.writeValueAsString(command)

        assertThat(mapper.readValue<CredentialCommand>(json)).isEqualTo(command)
        assertThat(mapper.readTree(json).get("state").asString()).isEqualTo("REVOKED")
    }

    @Test
    fun `적용 응답과 스냅샷 항목도 왕복한다`() {
        val response = CredentialApplyResponse(CredentialApplyResult.STALE, appliedVersion = 2, replayed = true)
        val entry = CredentialEntry("res-1:room-101", "dl-101", CredentialState.ACTIVE, 1, "2027-01-04T06:00:00Z", "2027-01-06T02:00:00Z")

        assertThat(mapper.readValue<CredentialApplyResponse>(mapper.writeValueAsString(response))).isEqualTo(response)
        assertThat(mapper.readValue<List<CredentialEntry>>(mapper.writeValueAsString(listOf(entry)))).containsExactly(entry)
    }

    @Test
    fun `명령 본문의 상태나 버전을 바꾸면 서명이 맞지 않는다`() {
        val path = DoorlockApiPaths.credential("res-1:room-101")
        val body = mapper.writeValueAsString(command)
        val header = ChannelSignature.sign("dev-only-doorlock-secret", "PUT", path, body, 1_800_000_000L)
        fun verify(b: String) = ChannelSignature.verify("dev-only-doorlock-secret", header, "PUT", path, b, 1_800_000_000L)

        assertThat(verify(body)).isEqualTo(Verification.VALID)
        assertThat(verify(mapper.writeValueAsString(command.copy(state = CredentialState.ACTIVE)))).isEqualTo(Verification.MISMATCH)
        assertThat(verify(mapper.writeValueAsString(command.copy(version = 3)))).isEqualTo(Verification.MISMATCH)
    }

    @Test
    fun `도어락 경로와 전달 대상 이름이 고정되어 있다`() {
        assertThat(DoorlockApiPaths.credential("res-1:room-101")).isEqualTo("/doorlock/credentials/res-1:room-101")
        assertThat(DoorlockApiPaths.CREDENTIALS).isEqualTo("/doorlock/credentials")
        assertThat(DoorlockApiPaths.DESTINATION).isEqualTo("doorlock")
        assertThat(ResourceType.entries).contains(ResourceType.CREDENTIAL)
    }

    @Test
    fun `권한 id는 예약과 객실로 만든다`() {
        assertThat(CredentialIds.of("res-1", "room-101")).isEqualTo("res-1:room-101")
    }
}
