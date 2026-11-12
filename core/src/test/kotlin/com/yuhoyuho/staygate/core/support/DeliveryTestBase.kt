package com.yuhoyuho.staygate.core.support

import com.yuhoyuho.staygate.contracts.channel.ResourceType
import com.yuhoyuho.staygate.core.outbox.OutboxDelivery
import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.data.mongodb.core.query.Criteria
import org.springframework.data.mongodb.core.query.Query
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

/**
 * 전달 테스트 공통: 매 테스트 전에 시뮬레이터 상태·장애 설정도 비운다.
 * 판정은 core DB(전달 작업·재고)와 시뮬레이터 상태(조회 API·/admin/stats)를 직접 읽어서 한다 (구현 명세 8.1).
 */
abstract class DeliveryTestBase : IntegrationTestBase() {

    @Autowired
    protected lateinit var simulator: ChannelSimulator

    private val json = JsonMapper.builder().build()

    @BeforeEach
    fun 시뮬레이터_초기화() {
        simulator.reset()
    }

    /** 채널이 노출 중인 재고 한 칸. 없으면 null. */
    protected fun exposed(channel: String, roomTypeId: String, date: String): JsonNode? =
        simulator.send("GET", "/channels/$channel/inventory/$roomTypeId/$date").takeIf { it.statusCode() == 200 }?.let { json.readTree(it.body()) }

    /** 채널의 수신 통계 (applied·replayed·stale·duplicateApplies·faults). */
    protected fun stats(channel: String): JsonNode = json.readTree(simulator.send("GET", "/admin/stats").body()).get(channel)

    protected fun faults(channel: String, settings: String) {
        check(simulator.send("PUT", "/admin/faults/$channel", settings).statusCode() == 200) { "장애 설정 실패: $settings" }
    }

    protected fun clearFaults() {
        simulator.send("DELETE", "/admin/faults")
    }

    protected fun job(destination: String, type: ResourceType, key: String): OutboxDelivery = mongoTemplate.findOne(
        Query(Criteria.where("destination").`is`(destination).and("resourceType").`is`(type).and("resourceKey").`is`(key)),
        OutboxDelivery::class.java,
    ) ?: error("전달 작업이 없습니다: $destination $type $key")

    protected fun jobs(destination: String): List<OutboxDelivery> =
        mongoTemplate.find(Query(Criteria.where("destination").`is`(destination)), OutboxDelivery::class.java)
}
