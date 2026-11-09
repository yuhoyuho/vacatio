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
