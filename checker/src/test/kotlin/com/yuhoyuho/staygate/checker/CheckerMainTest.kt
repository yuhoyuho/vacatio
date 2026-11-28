package com.yuhoyuho.staygate.checker

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class CheckerMainTest {

    @Test
    fun `접속 주소는 인자가 환경 변수보다 우선한다`() {
        val uri = resolveUri(arrayOf("--uri=mongodb://arg:1/db"), mapOf("STAYGATE_MONGO_URI" to "mongodb://env:1/db"))

        assertThat(uri).isEqualTo("mongodb://arg:1/db")
    }

    @Test
    fun `인자가 없으면 환경 변수, 둘 다 없으면 core와 같은 기본 주소를 쓴다`() {
        assertThat(resolveUri(emptyArray(), mapOf("STAYGATE_MONGO_URI" to "mongodb://env:1/db")))
            .isEqualTo("mongodb://env:1/db")
        assertThat(resolveUri(emptyArray(), emptyMap()))
            .isEqualTo("mongodb://localhost:27017/staygate?directConnection=true")
    }

    @Test
    fun `기본 등록 검사는 Phase 1 검사 5종, 모델 B 외부 상태 검사, Phase 4 객실·권한 검사 5종, Phase 5 가격 검사 3종이다`() {
        assertThat(registeredChecks.map { it.name }).containsExactly(
            "over-confirm", "counter-range", "counter-match", "ledger-replay", "ledger-reservation", "external-state",
            "room-night-unique", "room-assignment", "rooms-capacity", "credential-window", "credential-desired",
            "price-snapshot", "rate-version-ref", "rate-version-unique",
        )
    }

    @Test
    fun `Mongo에 접속할 수 없으면 위반 없음이 아니라 실행 오류(2)로 끝난다`() {
        // 아무것도 듣지 않는 포트. 서버 선택 제한 시간 안에 실패해야 한다.
        val code = runChecker("mongodb://localhost:1/staygate?directConnection=true&serverSelectionTimeoutMS=500", emptyList())

        assertThat(code).isEqualTo(2)
    }
}
