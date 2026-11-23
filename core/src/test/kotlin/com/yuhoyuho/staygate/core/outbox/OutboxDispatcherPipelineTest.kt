package com.yuhoyuho.staygate.core.outbox

import com.yuhoyuho.staygate.core.channel.ChannelProperties
import com.yuhoyuho.staygate.core.support.IntegrationTest
import com.yuhoyuho.staygate.core.support.IntegrationTestBase
import io.micrometer.core.instrument.MeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import com.yuhoyuho.staygate.core.doorlock.DoorlockProperties
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.data.mongodb.core.MongoTemplate
import org.springframework.data.mongodb.core.query.Criteria
import org.springframework.data.mongodb.core.query.Query
import java.time.Instant
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 디스패처 파이프라인 (ADR 0010 U0-6 재검토): 한 배치의 enqueue·mark가 끝나기 전에 다음 배치를 읽어 겹쳐 처리한다.
 * 같은 이벤트를 두 배치가 동시에 처리하지 않아야 하고, 순서가 뒤바뀌어 끝나도 결과(목표 버전 = 최대)는 같아야 한다.
 */
@IntegrationTest
class OutboxDispatcherPipelineTest(
    @Autowired private val outbox: OutboxWriter,
    @Autowired private val channels: ChannelProperties,
    @Autowired private val meterRegistry: MeterRegistry,
) : IntegrationTestBase() {

    /** 첫 enqueueAll 호출을 [release]까지 붙잡고, 호출마다 받은 이벤트 버전을 기록한다. */
    private class GatedStore(mongoTemplate: MongoTemplate) : DeliveryStore(mongoTemplate) {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls = AtomicInteger()
        val failNext = AtomicInteger()
        val versions: MutableList<Long> = Collections.synchronizedList(mutableListOf())

        override fun enqueueAll(changes: List<DeliveryChange>, now: Instant) {
            val call = calls.incrementAndGet()
            versions += changes.map { it.version }.distinct()
            if (call == 1) {
                entered.countDown()
                check(release.await(10, TimeUnit.SECONDS)) { "테스트가 첫 배치를 풀어 주지 않았다" }
            }
            if (failNext.getAndUpdate { (it - 1).coerceAtLeast(0) } > 0) error("일시 장애 (테스트)")
            super.enqueueAll(changes, now)
        }
    }

    private val created = mutableListOf<OutboxDispatcher>()

    private fun dispatcher(store: DeliveryStore, pipeline: Int = 2) =
        OutboxDispatcher(mongoTemplate, store, channels, meterRegistry, clock, DoorlockProperties(), batchSize = 100, pipeline = pipeline).also { created += it }

    @AfterEach
    fun 디스패처_종료() = created.forEach { it.destroy() }

    private fun undispatched() = mongoTemplate.count(Query(Criteria.where("dispatched").`is`(false)), OutboxEvent::class.java)

    private fun deliveries() = mongoTemplate.findAll(OutboxDelivery::class.java)

    @Test
    fun `앞 배치가 끝나기 전에 다음 배치를 읽되 처리 중인 이벤트는 다시 읽지 않는다`() {
        val store = GatedStore(mongoTemplate)
        val dispatcher = dispatcher(store)
        outbox.inventory("rt-1", "2026-12-24", 1)

        val first = dispatcher.pump()
        assertThat(store.entered.await(10, TimeUnit.SECONDS)).isTrue() // 첫 배치가 enqueue 도중에 멈춰 있다
        outbox.inventory("rt-1", "2026-12-25", 1)
        val second = dispatcher.pump()
        second.forEach { it.get(10, TimeUnit.SECONDS) } // 첫 배치를 기다리지 않고 끝난다

        assertThat(store.calls.get()).isEqualTo(2)
        assertThat(undispatched()).isEqualTo(1) // 첫 배치의 이벤트만 아직 처리 중
        store.release.countDown()
        first.forEach { it.get(10, TimeUnit.SECONDS) }

        assertThat(dispatcher.pump()).isEmpty() // 남은 이벤트가 없다 → 같은 이벤트를 두 번 넘기지 않았다
        assertThat(store.calls.get()).isEqualTo(2)
        assertThat(undispatched()).isZero()
        assertThat(deliveries().map { it.resourceKey }.toSet()).containsExactlyInAnyOrder("rt-1:2026-12-24", "rt-1:2026-12-25")
    }

    @Test
    fun `겹친 배치가 순서를 바꿔 끝나도 같은 리소스의 목표 버전은 최대값이다`() {
        val store = GatedStore(mongoTemplate)
        val dispatcher = dispatcher(store)
        outbox.inventory("rt-1", "2026-12-24", 1)
        val older = dispatcher.pump()
        assertThat(store.entered.await(10, TimeUnit.SECONDS)).isTrue()

        outbox.inventory("rt-1", "2026-12-24", 2) // 같은 리소스의 새 버전이 뒤 배치로 먼저 반영된다
        dispatcher.pump().forEach { it.get(10, TimeUnit.SECONDS) }
        store.release.countDown() // 오래된 버전 1이 나중에 반영된다
        older.forEach { it.get(10, TimeUnit.SECONDS) }

        assertThat(store.versions).containsExactly(1L, 2L)
        val jobs = deliveries().filter { it.resourceKey == "rt-1:2026-12-24" }
        assertThat(jobs).hasSize(channels.names.size).allSatisfy { assertThat(it.targetVersion).isEqualTo(2) }
        assertThat(undispatched()).isZero()
    }

    @Test
    fun `배치가 실패하면 그 이벤트를 처리 중 목록에서 빼서 다음 조회에서 다시 시도한다`() {
        val store = GatedStore(mongoTemplate).apply { release.countDown(); failNext.set(1) }
        val dispatcher = dispatcher(store)
        outbox.inventory("rt-1", "2026-12-24", 1)

        dispatcher.pump().forEach { runCatching { it.get(10, TimeUnit.SECONDS) } }
        assertThat(undispatched()).isEqualTo(1)

        dispatcher.pump().forEach { it.get(10, TimeUnit.SECONDS) }

        assertThat(store.calls.get()).isEqualTo(2)
        assertThat(undispatched()).isZero()
        assertThat(deliveries()).hasSize(channels.names.size)
    }

    @Test
    fun `동시에 처리하는 배치 수는 파이프라인 크기를 넘지 않는다`() {
        val store = GatedStore(mongoTemplate)
        val dispatcher = dispatcher(store, pipeline = 1)
        outbox.inventory("rt-1", "2026-12-24", 1)
        val first = dispatcher.pump()
        assertThat(store.entered.await(10, TimeUnit.SECONDS)).isTrue()
        outbox.inventory("rt-1", "2026-12-25", 1)

        assertThat(dispatcher.pump()).isEmpty() // 자리가 없어 새 배치를 시작하지 않는다

        store.release.countDown()
        first.forEach { it.get(10, TimeUnit.SECONDS) }
        dispatcher.pump().forEach { it.get(10, TimeUnit.SECONDS) }
        assertThat(undispatched()).isZero()
    }
}
