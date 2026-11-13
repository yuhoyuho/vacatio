package com.yuhoyuho.staygate.core.channel

import com.yuhoyuho.staygate.contracts.channel.ApplyResponse
import com.yuhoyuho.staygate.contracts.channel.InventoryCommand
import com.yuhoyuho.staygate.contracts.channel.InventoryEntry
import com.yuhoyuho.staygate.contracts.channel.ReservationStatusCommand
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

/**
 * 유형 1 어댑터: JSON REST (구현 명세 5.1 수신 계약). core → 시뮬레이터 요청은 서명하지 않는다 (가상 내부망 가정, README에 명시).
 * - 200 / 409 → Acknowledged (409 본문은 STALE + 현재 반영 버전)
 * - 5xx → SERVER_ERROR / 그 밖의 4xx → CONTRACT_ERROR
 * - 읽기 타임아웃 → TIMEOUT / 연결 실패·연결 타임아웃 → CONNECTION
 *
 * JDK HttpClient를 쓴다: 연결 타임아웃은 클라이언트에, 응답 대기 타임아웃은 요청마다 건다. 자체 재시도는 없다 (워커가 한다).
 */
@Component
class Type1ChannelAdapter(private val properties: ChannelProperties, private val jsonMapper: JsonMapper) : ChannelPort {

    private val http: HttpClient = HttpClient.newBuilder().connectTimeout(properties.connectTimeout).build()

    override fun sendInventory(channel: String, roomTypeId: String, date: String, command: InventoryCommand): SendResult =
        put("/channels/${seg(channel)}/inventory/${seg(roomTypeId)}/${seg(date)}", jsonMapper.writeValueAsString(command))

    override fun sendReservation(channel: String, reservationId: String, command: ReservationStatusCommand): SendResult =
        put("/channels/${seg(channel)}/reservations/${seg(reservationId)}", jsonMapper.writeValueAsString(command))

    override fun inventorySnapshot(channel: String): SnapshotResult {
        val request = HttpRequest.newBuilder(URI.create(properties.baseUrl + "/channels/${seg(channel)}/inventory"))
            .timeout(properties.readTimeout)
            .GET()
            .build()
        val response = when (val r = exchange(request)) {
            is Exchange.Response -> r.response
            is Exchange.Error -> return SnapshotResult.Failed(r.kind, r.detail)
        }
        val status = response.statusCode()
        return when {
            status == 200 -> try {
                SnapshotResult.Entries(jsonMapper.readValue(response.body(), Array<InventoryEntry>::class.java).toList())
            } catch (e: Exception) {
                SnapshotResult.Failed(FailureKind.CONTRACT_ERROR, "본문을 읽을 수 없음: ${e.message}")
            }
            status >= 500 -> SnapshotResult.Failed(FailureKind.SERVER_ERROR, "HTTP $status")
            else -> SnapshotResult.Failed(FailureKind.CONTRACT_ERROR, "HTTP $status")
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

    private fun put(path: String, body: String): SendResult {
        val request = HttpRequest.newBuilder(URI.create(properties.baseUrl + path))
            .timeout(properties.readTimeout)
            .header("Content-Type", "application/json")
            .PUT(HttpRequest.BodyPublishers.ofString(body))
            .build()
        val response = when (val r = exchange(request)) {
            is Exchange.Response -> r.response
            is Exchange.Error -> return SendResult.Failed(r.kind, r.detail)
        }
        val status = response.statusCode()
        return when {
            status == 200 || status == 409 -> try {
                SendResult.Acknowledged(jsonMapper.readValue(response.body(), ApplyResponse::class.java))
            } catch (e: Exception) {
                SendResult.Failed(FailureKind.CONTRACT_ERROR, "HTTP $status 본문을 읽을 수 없음: ${e.message}")
            }
            status >= 500 -> SendResult.Failed(FailureKind.SERVER_ERROR, "HTTP $status")
            else -> SendResult.Failed(FailureKind.CONTRACT_ERROR, "HTTP $status")
        }
    }

    private fun seg(value: String) = URLEncoder.encode(value, Charsets.UTF_8).replace("+", "%20")
}
