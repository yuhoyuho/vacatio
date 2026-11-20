package com.yuhoyuho.staygate.core.channel

import com.yuhoyuho.staygate.contracts.channel.ChannelModel
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test

/** 채널 모델 설정 (ADR 0012-1): 기본은 전부 A, `model-b`에 적은 채널만 B. */
class ChannelPropertiesTest {

    @Test
    fun `설정하지 않으면 모든 채널이 모델 A다`() {
        val props = ChannelProperties()

        assertThat(props.names.map(props::model)).containsOnly(ChannelModel.A)
    }

    @Test
    fun `model-b에 적은 채널만 모델 B다`() {
        val props = ChannelProperties(modelB = listOf("airbnb", "booking"))

        assertThat(props.model("airbnb")).isEqualTo(ChannelModel.B)
        assertThat(props.model("booking")).isEqualTo(ChannelModel.B)
        assertThat(props.model("naver")).isEqualTo(ChannelModel.A)
    }

    @Test
    fun `알 수 없는 채널을 모델 B로 적으면 시작하지 않는다`() {
        assertThatThrownBy { ChannelProperties(modelB = listOf("unknown-ota")) }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("unknown-ota")
    }
}
