package com.yuhoyuho.staygate.core

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.bson.Document
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.testcontainers.service.connection.ServiceConnection
import org.springframework.data.mongodb.core.MongoTemplate
import org.springframework.transaction.support.TransactionTemplate
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.mongodb.MongoDBContainer

/**
 * Phase 0 B2: 실제 Mongo(단일 노드 replica set)에서 멀티 도큐먼트 트랜잭션이
 * 커밋·롤백되는지 확인한다. Phase 1의 여러 날짜 원자적 HOLD가 이 전제 위에 선다.
 *
 * Docker가 없으면 건너뛴다(로컬 Windows). CI(ubuntu 러너)에서는 항상 실행된다.
 */
@SpringBootTest
@Testcontainers(disabledWithoutDocker = true)
class MongoTransactionTest(
    @Autowired private val mongoTemplate: MongoTemplate,
    @Autowired private val transactionTemplate: TransactionTemplate,
) {
    companion object {
        // Testcontainers 2.x는 replica set이 기본값이 아니다(1.x와 다름) → withReplicaSet() 필수.
        // 이미지 태그는 Gradle이 infra/docker-compose.yml에서 읽어 넘긴다 (유일한 출처, ADR 0006).
        @Container
        @ServiceConnection
        @JvmStatic
        val mongo: MongoDBContainer = MongoDBContainer(
            System.getProperty("staygate.mongo.image") ?: error("staygate.mongo.image 시스템 속성이 없습니다 (Gradle로 실행)"),
        ).withReplicaSet()

        private const val COLLECTION = "tx_smoke"
    }

    @BeforeEach
    fun 컬렉션_비우기() {
        mongoTemplate.dropCollection(COLLECTION)
        mongoTemplate.createCollection(COLLECTION)
    }

    @Test
    fun `Mongo가 replica set 멤버로 기동되어 있다`() {
        val hello = mongoTemplate.executeCommand(Document("hello", 1))

        assertThat(hello.getString("setName")).isNotBlank()
        assertThat(hello.getBoolean("isWritablePrimary")).isTrue()
    }

    @Test
    fun `트랜잭션 안의 여러 쓰기는 커밋되면 함께 반영된다`() {
        transactionTemplate.executeWithoutResult {
            mongoTemplate.insert(Document("date", "2026-12-01"), COLLECTION)
            mongoTemplate.insert(Document("date", "2026-12-02"), COLLECTION)
        }

        assertThat(mongoTemplate.getCollection(COLLECTION).countDocuments()).isEqualTo(2)
    }

    @Test
    fun `트랜잭션 도중 예외가 나면 앞선 쓰기까지 모두 롤백된다`() {
        assertThatThrownBy {
            transactionTemplate.executeWithoutResult {
                mongoTemplate.insert(Document("date", "2026-12-01"), COLLECTION)
                mongoTemplate.insert(Document("date", "2026-12-02"), COLLECTION)
                error("마지막 날짜 매진")
            }
        }.isInstanceOf(IllegalStateException::class.java)

        assertThat(mongoTemplate.getCollection(COLLECTION).countDocuments()).isZero()
    }
}
