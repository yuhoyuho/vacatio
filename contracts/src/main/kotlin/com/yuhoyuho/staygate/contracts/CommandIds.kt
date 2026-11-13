package com.yuhoyuho.staygate.contracts

import com.yuhoyuho.staygate.contracts.channel.ResourceType
import java.security.MessageDigest

/**
 * `commandId = hash(대상, 리소스, 버전)` (PLAN 5.4, ADR 0003-5).
 * - 같은 버전을 다시 보내면 같은 commandId → 수신 측은 저장된 결과를 돌려준다 (응답 유실 후 재시도).
 * - 보내는 버전이 바뀌면 commandId도 바뀐다 → 최신 상태로 교체한 명령이 "이미 처리함"으로 무시되지 않는다.
 * 전달 작업 ID(deliveryJobId)와는 별개다. 작업은 재시도·교체가 일어나도 그대로다.
 */
object CommandIds {

    fun of(destination: String, resourceType: ResourceType, resourceKey: String, version: Long): String {
        // 길이를 앞에 붙여 경계를 고정한다. 단순 구분자 연결은 "na"+"ver:rt"와 "naver"+"rt" 같은 입력을 섞을 수 있다
        val canonical = listOf(destination, resourceType.name, resourceKey, version.toString())
            .joinToString("") { "${it.length}:$it" }
        return MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8)).toHex()
    }
}

internal fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
