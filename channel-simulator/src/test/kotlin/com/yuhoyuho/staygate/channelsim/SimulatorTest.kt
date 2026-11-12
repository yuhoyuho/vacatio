package com.yuhoyuho.staygate.channelsim

import org.springframework.boot.test.context.SpringBootTest

/**
 * 시뮬레이터 Spring 테스트. 설정 파일 이름이 `channel-simulator.yml`이라 테스트에서도 같은 이름을 쓴다.
 * (core 테스트가 시뮬레이터를 같은 JVM에 띄울 때 두 앱의 `application.yml`이 클래스패스에서 겹치지 않게 하려는 것, ADR 0008-5)
 */
@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.RUNTIME)
@SpringBootTest(properties = ["spring.config.name=${ChannelSimulatorApplication.CONFIG_NAME}"])
annotation class SimulatorTest
