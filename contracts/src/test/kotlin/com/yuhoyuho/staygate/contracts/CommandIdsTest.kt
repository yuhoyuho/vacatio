package com.yuhoyuho.staygate.contracts

import com.yuhoyuho.staygate.contracts.channel.ResourceType
import org.assertj.core.api.Assertions.assertThat
import kotlin.test.Test

class CommandIdsTest {

    @Test
    fun `같은 대상·리소스·버전이면 언제 만들어도 같은 commandId다`() {
        val first = CommandIds.of("naver", ResourceType.INVENTORY, "rt-1:2026-12-24", 5)
        val second = CommandIds.of("naver", ResourceType.INVENTORY, "rt-1:2026-12-24", 5)

        assertThat(first).isEqualTo(second).hasSize(64).matches("[0-9a-f]+")
    }

    @Test
    fun `보내는 버전이 바뀌면 commandId도 바뀐다`() {
        // 최신 상태로 교체한 명령에 예전 commandId를 쓰면 수신 측이 이미 처리한 명령으로 보고 무시한다 (PLAN 5.4)
        assertThat(CommandIds.of("naver", ResourceType.INVENTORY, "rt-1:2026-12-24", 6))
            .isNotEqualTo(CommandIds.of("naver", ResourceType.INVENTORY, "rt-1:2026-12-24", 5))
    }

    @Test
    fun `대상·리소스 종류·리소스 키 중 하나만 달라도 commandId가 다르다`() {
        val base = CommandIds.of("naver", ResourceType.INVENTORY, "rt-1:2026-12-24", 5)

        assertThat(
            listOf(
                CommandIds.of("agoda", ResourceType.INVENTORY, "rt-1:2026-12-24", 5),
                CommandIds.of("naver", ResourceType.RESERVATION, "rt-1:2026-12-24", 5),
                CommandIds.of("naver", ResourceType.INVENTORY, "rt-1:2026-12-25", 5),
            ),
        ).doesNotContain(base).doesNotHaveDuplicates()
    }

    @Test
    fun `구분자를 옮겨 붙여도 다른 입력과 같은 commandId가 되지 않는다`() {
        // "na" + "ver:rt" 와 "naver" + "rt"처럼 경계만 다른 입력이 같은 문자열로 이어지면 안 된다
        assertThat(CommandIds.of("na", ResourceType.INVENTORY, "ver:rt", 1))
            .isNotEqualTo(CommandIds.of("naver", ResourceType.INVENTORY, "rt", 1))
    }
}
