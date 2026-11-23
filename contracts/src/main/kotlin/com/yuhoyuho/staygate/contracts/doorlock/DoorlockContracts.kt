package com.yuhoyuho.staygate.contracts.doorlock

/*
 * 도어락 게이트웨이 가상 계약 (PLAN 5.5, ADR 0013). 실제 업체 API를 재현한 것이 아니다.
 * core → 도어락 명령은 HMAC 서명(ChannelSignature 규칙, 헤더 [DoorlockApiPaths.SIGNATURE_HEADER])을 붙인다.
 * 날짜·시각은 ISO-8601 UTC Instant 문자열이다.
 */

/** 권한 상태. 회수(REVOKED) 뒤 같은 권한을 다시 ACTIVE로 만드는 경로는 없다 (ADR 0013-5). */
enum class CredentialState { ACTIVE, REVOKED }

/** 권한 id = 예약 × 객실 (PLAN 5.4 표). */
object CredentialIds {
    fun of(reservationId: String, roomId: String): String = "$reservationId:$roomId"
}

/**
 * core → 도어락: 권한 상태. `PUT /doorlock/credentials/{credentialId}`
 * [version]은 Credential.version이다. 도어락은 권한마다 lastAppliedVersion을 두고 같거나 낮은 버전은 STALE로 무시한다.
 * 회수가 먼저 와도 묘비(REVOKED, version)를 남긴다 → 뒤늦은 v1이 권한을 되살리지 못한다 (ADR 0013-4).
 */
data class CredentialCommand(
    val commandId: String,
    val deviceId: String,
    val state: CredentialState,
    val validFrom: String,
    val validUntil: String,
    val version: Long,
)

enum class CredentialApplyResult { APPLIED, STALE }

/** 적용 응답 (항상 200). [replayed]는 같은 commandId 재전송에 저장된 결과를 돌려줬다는 뜻이다. */
data class CredentialApplyResponse(val result: CredentialApplyResult, val appliedVersion: Long, val replayed: Boolean = false)

/** 도어락이 가진 권한 하나 (묘비 포함). 대사와 독립 검사기가 `GET /doorlock/credentials`로 읽는다. */
data class CredentialEntry(
    val credentialId: String,
    val deviceId: String,
    val state: CredentialState,
    val appliedVersion: Long,
    val validFrom: String,
    val validUntil: String,
)

object DoorlockApiPaths {
    /** 전달 작업의 대상 이름 (outbox_deliveries.destination). */
    const val DESTINATION = "doorlock"
    const val SIGNATURE_HEADER = "X-Doorlock-Signature"
    const val CREDENTIALS = "/doorlock/credentials"

    fun credential(credentialId: String): String = "$CREDENTIALS/$credentialId"
}
