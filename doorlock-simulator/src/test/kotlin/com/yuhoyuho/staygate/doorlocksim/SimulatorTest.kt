package com.yuhoyuho.staygate.doorlocksim

import com.yuhoyuho.staygate.contracts.ChannelSignature
import com.yuhoyuho.staygate.contracts.doorlock.DoorlockApiPaths
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.put
import java.time.Instant

/** 도어락 시뮬레이터 Spring 테스트. 설정 파일 이름이 `doorlock-simulator.yml`이라 테스트에서도 같은 이름을 쓴다. */
@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.RUNTIME)
@SpringBootTest(properties = ["spring.config.name=${DoorlockSimulatorApplication.CONFIG_NAME}"])
annotation class SimulatorTest

/** 서명된 권한 명령을 보낸다 (core와 같은 HMAC 규칙, 벽시계 기준). */
fun MockMvc.putCredential(
    credentialId: String,
    body: String,
    secret: String = "dev-only-doorlock-secret",
    signature: String? = ChannelSignature.sign(secret, "PUT", DoorlockApiPaths.credential(credentialId), body, Instant.now().epochSecond),
): ResultActionsDsl = put(DoorlockApiPaths.credential(credentialId)) {
    contentType = MediaType.APPLICATION_JSON
    content = body
    signature?.let { header(DoorlockApiPaths.SIGNATURE_HEADER, it) }
}

fun command(
    version: Long,
    state: String = "ACTIVE",
    commandId: String = "cmd-$version-$state",
    deviceId: String = "dl-101",
    validFrom: String = "2027-01-04T06:00:00Z",
    validUntil: String = "2027-01-06T02:00:00Z",
) = """{"commandId":"$commandId","deviceId":"$deviceId","state":"$state","validFrom":"$validFrom","validUntil":"$validUntil","version":$version}"""
