package com.yuhoyuho.staygate.core.support

import com.yuhoyuho.staygate.channelsim.receive.ChannelStore
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.ApplicationContext
import org.springframework.data.mongodb.core.MongoTemplate

/**
 * ADR 0008-5 위험 확인: 시뮬레이터를 core 테스트 JVM에 띄워도 두 앱이 서로 섞이지 않고 실제 HTTP로 통신한다.
 * 이 테스트가 깨지면 core의 전달 테스트(U5~U7) 전체의 전제가 깨진 것이다.
 */
@IntegrationTest
@WithChannelSimulator
class ChannelSimulatorInJvmTest(
    @Autowired private val simulator: ChannelSimulator,
    @Autowired private val coreContext: ApplicationContext,
    @Value("\${staygate.channels.base-url}") private val baseUrl: String,
) : IntegrationTestBase() {

    @Test
    fun `시뮬레이터는 랜덤 포트로 떠서 core 설정에 주소가 등록된다`() {
        assertThat(simulator.port).isPositive().isNotEqualTo(8081)
        assertThat(baseUrl).isEqualTo("http://localhost:${simulator.port}")
    }

    @Test
    fun `실제 HTTP로 재고 명령을 보내고 조회할 수 있다`() {
        simulator.reset()

        val put = simulator.send("PUT", "/channels/naver/inventory/rt-1/2026-12-24", """{"commandId":"c1","available":3,"version":1}""")
        val get = simulator.send("GET", "/channels/naver/inventory/rt-1/2026-12-24")

        assertThat(put.statusCode()).isEqualTo(200)
        assertThat(get.body()).contains("\"available\":3")
    }

    @Test
    fun `두 앱의 빈과 설정이 섞이지 않는다`() {
        assertThat(coreContext.getBeanNamesForType(ChannelStore::class.java)).isEmpty()
        assertThat(simulator.context.getBeanNamesForType(MongoTemplate::class.java)).isEmpty()
        assertThat(simulator.context.environment.getProperty("spring.application.name")).isEqualTo("staygate-channel-simulator")
        assertThat(coreContext.environment.getProperty("spring.application.name")).isEqualTo("staygate-core")
    }
}
