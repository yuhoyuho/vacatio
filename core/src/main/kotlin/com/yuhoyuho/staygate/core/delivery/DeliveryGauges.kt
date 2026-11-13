package com.yuhoyuho.staygate.core.delivery

import com.yuhoyuho.staygate.core.channel.ChannelProperties
import com.yuhoyuho.staygate.core.outbox.DeliveryStatus
import com.yuhoyuho.staygate.core.outbox.OutboxDelivery
import com.yuhoyuho.staygate.core.outbox.OutboxEvent
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Tag
import org.bson.Document
import org.springframework.data.mongodb.core.MongoTemplate
import org.springframework.data.mongodb.core.aggregation.Aggregation
import org.springframework.data.mongodb.core.query.Criteria
import org.springframework.data.mongodb.core.query.Query
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import java.util.concurrent.atomic.AtomicLong

/**
 * 전달 적체 게이지 (구현 명세 10절). 문서 수를 세는 쿼리라 주기적으로(기본 5초) 갱신하고, 게이지는 마지막 값을 보여준다.
 * - `staygate.outbox.undispatched`: 아직 대상별 작업으로 나누지 않은 outbox 이벤트
 * - `staygate.delivery.pending{destination}`: 보낼 것이 남은 작업 (PENDING + IN_FLIGHT)
 * - `staygate.delivery.dlq{destination}`: DLQ 작업 (새 버전·대사가 다시 열기 전까지)
 */
@Component
class DeliveryGauges(
    private val mongoTemplate: MongoTemplate,
    private val channels: ChannelProperties,
    meterRegistry: MeterRegistry,
) {
    private val undispatched = AtomicLong()
    private val pending = channels.names.associateWith { AtomicLong() }
    private val dlq = channels.names.associateWith { AtomicLong() }

    init {
        meterRegistry.gauge("staygate.outbox.undispatched", undispatched) { it.get().toDouble() }
        channels.names.forEach { ch ->
            meterRegistry.gauge("staygate.delivery.pending", listOf(Tag.of("destination", ch)), pending.getValue(ch)) { it.get().toDouble() }
            meterRegistry.gauge("staygate.delivery.dlq", listOf(Tag.of("destination", ch)), dlq.getValue(ch)) { it.get().toDouble() }
        }
    }

    @Scheduled(fixedDelayString = "\${staygate.delivery.gauge-interval:5s}")
    fun refresh() {
        undispatched.set(mongoTemplate.count(Query(Criteria.where("dispatched").`is`(false)), OutboxEvent::class.java))
        val counts = mongoTemplate.aggregate(
            Aggregation.newAggregation(
                Aggregation.match(Criteria.where("status").`in`(DeliveryStatus.PENDING.name, DeliveryStatus.IN_FLIGHT.name, DeliveryStatus.DLQ.name)),
                Aggregation.group("destination", "status").count().`as`("n"),
            ),
            OutboxDelivery.COLLECTION,
            Document::class.java,
        ).mappedResults.map { doc ->
            val id = doc.get("_id", Document::class.java)
            Triple(id.getString("destination"), id.getString("status"), (doc.get("n") as Number).toLong())
        }
        channels.names.forEach { ch ->
            pending.getValue(ch).set(counts.filter { it.first == ch && it.second != DeliveryStatus.DLQ.name }.sumOf { it.third })
            dlq.getValue(ch).set(counts.filter { it.first == ch && it.second == DeliveryStatus.DLQ.name }.sumOf { it.third })
        }
    }
}
