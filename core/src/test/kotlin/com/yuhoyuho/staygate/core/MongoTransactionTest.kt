package com.yuhoyuho.staygate.core

import com.yuhoyuho.staygate.core.support.IntegrationTest
import com.yuhoyuho.staygate.core.support.IntegrationTestBase
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.bson.Document
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.transaction.support.TransactionTemplate

/**
 * Phase 0 B2: 실제 Mongo(단일 노드 replica set)에서 멀티 도큐먼트 트랜잭션이
 * 커밋·롤백되는지 확인한다. Phase 1의 여러 날짜 원자적 HOLD가 이 전제 위에 선다.
 */
@IntegrationTest
class MongoTransactionTest(@Autowired private val transactionTemplate: TransactionTemplate) : IntegrationTestBase() {

    companion object {
        private const val COLLECTION = "tx_smoke"
    }

    @BeforeEach
    fun 컬렉션_준비() {
        // 트랜잭션 안에서 컬렉션을 새로 만들지 않는다 (구현 명세 8절)
        if (!mongoTemplate.collectionExists(COLLECTION)) mongoTemplate.createCollection(COLLECTION)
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
