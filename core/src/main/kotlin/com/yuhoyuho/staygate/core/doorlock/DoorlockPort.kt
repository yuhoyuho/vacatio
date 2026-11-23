package com.yuhoyuho.staygate.core.doorlock

import com.yuhoyuho.staygate.contracts.ChannelSignature
import com.yuhoyuho.staygate.contracts.channel.ApplyResponse
import com.yuhoyuho.staygate.contracts.channel.ApplyResult
import com.yuhoyuho.staygate.contracts.doorlock.CredentialApplyResponse
import com.yuhoyuho.staygate.contracts.doorlock.CredentialApplyResult
import com.yuhoyuho.staygate.contracts.doorlock.CredentialCommand
import com.yuhoyuho.staygate.contracts.doorlock.CredentialEntry
import com.yuhoyuho.staygate.contracts.doorlock.DoorlockApiPaths
import com.yuhoyuho.staygate.core.channel.FailureKind
import com.yuhoyuho.staygate.core.channel.SendResult
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Configuration
import org.springframework.stereotype.Component
import tools.jackson.databind.json.JsonMapper
import java.io.IOException
import java.net.ConnectException
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpConnectTimeoutException
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpTimeoutException
import java.time.Clock
import java.time.Duration

/**
 * 도어락 게이트웨이 연동 설정 (`staygate.doorlock.*`, ADR 0013-8).
 * - [enabled]: 꺼져 있으면 권한 변경을 도어락 전달 작업으로 만들지 않고 대사도 하지 않는다
 * - [secret]: core → 도어락 명령의 HMAC 비밀키. 개발용 기본값, 실험·운영은 환경변수로 덮는다
 */
@ConfigurationProperties("staygate.doorlock")
data class DoorlockProperties(
    val enabled: Boolean = true,
    val baseUrl: String = "http://localhost:8082",
    val secret: String = "dev-only-doorlock-secret",
    val connectTimeout: Duration = Duration.ofMillis(500),
    val readTimeout: Duration = Duration.ofSeconds(2),
)

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(DoorlockProperties::class)
class DoorlockConfig

sealed interface CredentialSnapshot {
    data class Entries(val entries: List<CredentialEntry>) : CredentialSnapshot

    data class Failed(val kind: FailureKind, val detail: String) : CredentialSnapshot
}

/**
 * 도어락으로 권한 상태를 보내는 포트. 채널 포트와 같은 결과 타입(SendResult)을 돌려줘 전달 워커의 재시도·DLQ 판단을 그대로 쓴다.
 * 도어락의 STALE도 "그 버전까지 반영됨"이라 Acknowledged다.
 */
interface DoorlockPort {
    fun send(credentialId: String, command: CredentialCommand): SendResult

    /** 도어락이 가진 권한 전체 (묘비 포함, 대사용). */
    fun snapshot(): CredentialSnapshot
}

/**
 * HTTP 어댑터. 명령마다 HMAC 서명을 붙인다 (출입 권한이라 채널 명령과 달리 내부망 가정에 기대지 않는다).
 * 서명 시각은 **벽시계**다: 업무 시각(주입된 Clock)이 아니라 전송 시점의 신선도를 증명하는 값이고, 수신 측도 벽시계로 검사한다
 * (채널 시뮬레이터 → core 서명과 같은 방식).
 * - 200 → Acknowledged / 5xx·503 → SERVER_ERROR / 그 밖의 4xx(401 서명 포함) → CONTRACT_ERROR (재시도 없이 DLQ)
 * - 읽기 타임아웃 → TIMEOUT (같은 commandId 재시도로 해소) / 연결 실패 → CONNECTION
 */
@Component
class HttpDoorlockAdapter(private val properties: DoorlockProperties, private val jsonMapper: JsonMapper) : DoorlockPort {

    private val http: HttpClient = HttpClient.newBuilder().connectTimeout(properties.connectTimeout).build()
    private val wallClock: Clock = Clock.systemUTC()

    override fun send(credentialId: String, command: CredentialCommand): SendResult {
        val path = "${DoorlockApiPaths.CREDENTIALS}/${URLEncoder.encode(credentialId, Charsets.UTF_8).replace("+", "%20")}"
        val body = jsonMapper.writeValueAsString(command)
        val request = HttpRequest.newBuilder(URI.create(properties.baseUrl + path))
            .timeout(properties.readTimeout)
            .header("Content-Type", "application/json")
            .header(DoorlockApiPaths.SIGNATURE_HEADER, ChannelSignature.sign(properties.secret, "PUT", path, body, wallClock.instant().epochSecond))
            .PUT(HttpRequest.BodyPublishers.ofString(body))
            .build()
        val response = when (val r = exchange(request)) {
            is Exchange.Response -> r.response
            is Exchange.Error -> return SendResult.Failed(r.kind, r.detail)
        }
        val status = response.statusCode()
        return when {
            status == 200 -> try {
                val applied = jsonMapper.readValue(response.body(), CredentialApplyResponse::class.java)
                SendResult.Acknowledged(ApplyResponse(applied.result.toApplyResult(), applied.appliedVersion, applied.replayed))
            } catch (e: Exception) {
                SendResult.Failed(FailureKind.CONTRACT_ERROR, "HTTP 200 본문을 읽을 수 없음: ${e.message}")
            }
            status >= 500 -> SendResult.Failed(FailureKind.SERVER_ERROR, "HTTP $status")
            else -> SendResult.Failed(FailureKind.CONTRACT_ERROR, "HTTP $status")
        }
    }

    override fun snapshot(): CredentialSnapshot {
        val request = HttpRequest.newBuilder(URI.create(properties.baseUrl + DoorlockApiPaths.CREDENTIALS)).timeout(properties.readTimeout).GET().build()
        val response = when (val r = exchange(request)) {
            is Exchange.Response -> r.response
            is Exchange.Error -> return CredentialSnapshot.Failed(r.kind, r.detail)
        }
        val status = response.statusCode()
        return when {
            status == 200 -> try {
                CredentialSnapshot.Entries(jsonMapper.readValue(response.body(), Array<CredentialEntry>::class.java).toList())
            } catch (e: Exception) {
                CredentialSnapshot.Failed(FailureKind.CONTRACT_ERROR, "본문을 읽을 수 없음: ${e.message}")
            }
            status >= 500 -> CredentialSnapshot.Failed(FailureKind.SERVER_ERROR, "HTTP $status")
            else -> CredentialSnapshot.Failed(FailureKind.CONTRACT_ERROR, "HTTP $status")
        }
    }

    private sealed interface Exchange {
        data class Response(val response: HttpResponse<String>) : Exchange

        data class Error(val kind: FailureKind, val detail: String) : Exchange
    }

    private fun exchange(request: HttpRequest): Exchange = try {
        Exchange.Response(http.send(request, HttpResponse.BodyHandlers.ofString()))
    } catch (e: HttpConnectTimeoutException) {
        Exchange.Error(FailureKind.CONNECTION, "connect timeout: ${e.message}")
    } catch (e: HttpTimeoutException) {
        Exchange.Error(FailureKind.TIMEOUT, "read timeout after ${properties.readTimeout}")
    } catch (e: ConnectException) {
        Exchange.Error(FailureKind.CONNECTION, "connect failed: ${e.message ?: e.javaClass.simpleName}")
    } catch (e: IOException) {
        Exchange.Error(FailureKind.CONNECTION, "io: ${e.message ?: e.javaClass.simpleName}")
    } catch (e: InterruptedException) {
        Thread.currentThread().interrupt()
        Exchange.Error(FailureKind.CONNECTION, "interrupted")
    }

    private fun CredentialApplyResult.toApplyResult() = when (this) {
        CredentialApplyResult.APPLIED -> ApplyResult.APPLIED
        CredentialApplyResult.STALE -> ApplyResult.STALE
    }
}
