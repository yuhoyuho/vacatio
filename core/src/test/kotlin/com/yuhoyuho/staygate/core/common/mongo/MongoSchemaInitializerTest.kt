package com.yuhoyuho.staygate.core.common.mongo

import com.mongodb.client.model.IndexModel
import com.mongodb.client.model.IndexOptions
import com.mongodb.client.model.Indexes
import com.yuhoyuho.staygate.core.support.IntegrationTest
import com.yuhoyuho.staygate.core.support.IntegrationTestBase
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatCode
import org.bson.Document
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import java.util.concurrent.TimeUnit

@IntegrationTest
class MongoSchemaInitializerTest(@Autowired private val initializer: MongoSchemaInitializer) : IntegrationTestBase() {

    @TestConfiguration(proxyBeanMethods = false)
    class TestSchema {
        @Bean
        fun testCollectionSpec() = CollectionSpec(
            name = COLLECTION,
            indexes = listOf(
                IndexModel(
                    Indexes.ascending("clientId", "creationKey"),
                    IndexOptions().name("api_creation_key").unique(true)
                        .partialFilterExpression(Document("source", "API")),
                ),
                IndexModel(Indexes.ascending("createdAt"), IndexOptions().name("ttl_created_at").expireAfter(7L, TimeUnit.DAYS)),
            ),
        )
    }

    private fun indexes(): Map<String, Document> =
        mongoTemplate.getCollection(COLLECTION).listIndexes().associateBy { it.getString("name") }

    @Test
    fun `앱 시작 시 선언된 컬렉션과 인덱스를 만든다`() {
        assertThat(mongoTemplate.collectionExists(COLLECTION)).isTrue()

        val indexes = indexes()
        assertThat(indexes["api_creation_key"]!!.getBoolean("unique")).isTrue()
        assertThat(indexes["api_creation_key"]!!.get("partialFilterExpression", Document::class.java))
            .isEqualTo(Document("source", "API"))
        assertThat(indexes["ttl_created_at"]!!.get("expireAfterSeconds", Number::class.java).toLong())
            .isEqualTo(TimeUnit.DAYS.toSeconds(7))
    }

    @Test
    fun `테스트 Mongo는 TTL 모니터를 꺼서 고정 시계로 쓴 문서가 실제 시각 기준으로 지워지지 않는다`() {
        // 코드 리뷰 #5: 테스트 시계(2026-12-01)로 쓴 createdAt이 실제 시각 기준 TTL로 지워지면 시간에 따라 깨진다
        val parameter = mongoTemplate.mongoDatabaseFactory.getMongoDatabase("admin")
            .runCommand(Document(mapOf("getParameter" to 1, "ttlMonitorEnabled" to 1)))

        assertThat(parameter.getBoolean("ttlMonitorEnabled")).isFalse()
    }

    @Test
    fun `다시 실행해도 오류 없이 같은 상태를 유지한다`() {
        assertThatCode { initializer.initialize() }.doesNotThrowAnyException()

        assertThat(indexes().keys).contains("api_creation_key", "ttl_created_at")
    }

    @Test
    fun `partial unique 인덱스는 출처가 다른 문서끼리 충돌하지 않는다`() {
        val collection = mongoTemplate.getCollection(COLLECTION)

        collection.insertOne(Document(mapOf("source" to "API", "clientId" to "c1", "creationKey" to "k1")))
        // 출처가 CHANNEL이면 clientId·creationKey가 없어도(null) API 인덱스 대상이 아니다
        collection.insertOne(Document(mapOf("source" to "CHANNEL", "channel" to "naver", "externalReservationId" to "e1")))
        collection.insertOne(Document(mapOf("source" to "CHANNEL", "channel" to "agoda", "externalReservationId" to "e2")))

        assertThat(collection.countDocuments()).isEqualTo(3)
    }

    companion object {
        private const val COLLECTION = "schema_init_test"
    }
}
