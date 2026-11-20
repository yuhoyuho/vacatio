package com.yuhoyuho.staygate.core.channel

import com.yuhoyuho.staygate.contracts.channel.ChannelModel
import com.yuhoyuho.staygate.contracts.channel.Channels
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Configuration
import java.time.Duration

/**
 * 채널 연동 설정 (`staygate.channels.*`, 구현 명세 4.2·6절).
 * - [names]: 재고를 보낼 채널. 기본은 가짜 OTA 8개 전부
 * - [baseUrl]: 시뮬레이터 주소. 시뮬레이터 한 프로세스가 `/channels/{ch}/...`로 8개 채널을 모두 맡는다
 * - [secrets]: 채널별 HMAC 비밀키. 없으면 개발용 기본값(`dev-only-{ch}-secret`). 실험·CI는 환경변수로 덮는다
 * - [modelB]: 모델 B(채널 선확정) 채널. 기본 빈 값 = 전부 모델 A (ADR 0012-1)
 */
@ConfigurationProperties("staygate.channels")
data class ChannelProperties(
    val names: List<String> = Channels.ALL,
    val baseUrl: String = "http://localhost:8081",
    val secrets: Map<String, String> = emptyMap(),
    val connectTimeout: Duration = Duration.ofMillis(500),
    val readTimeout: Duration = Duration.ofSeconds(2),
    val modelB: List<String> = emptyList(),
) {
    init {
        require(names.all(Channels::isKnown)) { "알 수 없는 채널이 설정에 있습니다: ${names.filterNot(Channels::isKnown)}" }
        require(modelB.all(Channels::isKnown)) { "알 수 없는 채널이 model-b에 있습니다: ${modelB.filterNot(Channels::isKnown)}" }
    }

    fun secret(channel: String): String = secrets[channel] ?: "dev-only-$channel-secret"

    /** 채널 확정 모델 (ADR 0012-1). `staygate.channels.model-b`에 적은 채널만 B, 나머지는 A. */
    fun model(channel: String): ChannelModel = if (channel in modelB) ChannelModel.B else ChannelModel.A
}

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(ChannelProperties::class)
class ChannelConfig
