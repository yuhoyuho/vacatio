package com.yuhoyuho.staygate.core.support

import org.bson.Document
import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.data.mongodb.core.MongoTemplate
import org.springframework.data.redis.connection.RedisConnectionFactory

/**
 * 통합 테스트 공통 준비: 매 테스트 전에 데이터를 비우고 시계를 기본값으로 되돌린다.
 * 컬렉션을 drop하면 앱 시작 때 만든 인덱스까지 사라지므로 deleteMany로 문서만 지운다 (구현 명세 7.3).
 */
abstract class IntegrationTestBase {

    @Autowired
    protected lateinit var mongoTemplate: MongoTemplate

    @Autowired
    protected lateinit var clock: MutableClock

    @Autowired
    private lateinit var redisConnectionFactory: RedisConnectionFactory

    @BeforeEach
    fun 데이터와_시계_초기화() {
        // 문서의 시각은 고정 테스트 시계로 쓰지만 TTL은 Mongo 서버의 실제 시각으로 지운다 → 테스트 Mongo에서는 TTL 모니터를 끈다.
        // 끄지 않으면 실제 날짜가 테스트 시계 + 7일을 지나는 순간 멱등 기록이 지워져 테스트가 시간에 따라 깨진다 (코드 리뷰 #5)
        mongoTemplate.mongoDatabaseFactory.getMongoDatabase("admin")
            .runCommand(Document(mapOf("setParameter" to 1, "ttlMonitorEnabled" to false)))
        mongoTemplate.collectionNames
            .filterNot { it.startsWith("system.") }
            .forEach { mongoTemplate.getCollection(it).deleteMany(Document()) }
        flushRedis()
        clock.setTo(TestContainersConfig.DEFAULT_NOW)
    }

    protected fun flushRedis() {
        redisConnectionFactory.connection.use { it.serverCommands().flushAll() }
    }
}
