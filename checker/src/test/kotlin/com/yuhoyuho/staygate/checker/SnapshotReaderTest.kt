package com.yuhoyuho.staygate.checker

import com.mongodb.client.MongoClient
import com.mongodb.client.MongoClients
import org.assertj.core.api.Assertions.assertThat
import org.bson.Document
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.mongodb.MongoDBContainer

/**
 * PLAN 7절 "실행 중 검사": 예약 집계와 InventoryDay를 같은 스냅샷에서 읽어야
 * 서로 다른 시각에 읽어서 생기는 거짓 불일치가 없다. 그 전제를 실제 Mongo로 확인한다.
 */
@Testcontainers(disabledWithoutDocker = true)
class SnapshotReaderTest {

    companion object {
        // Testcontainers 2.x는 replica set이 기본값이 아니다 → withReplicaSet() 필수 (트랜잭션 전제).
        // 이미지 태그는 Gradle이 infra/docker-compose.yml에서 읽어 넘긴다 (유일한 출처, ADR 0006).
        @Container
        @JvmStatic
        val mongo: MongoDBContainer = MongoDBContainer(
            System.getProperty("staygate.mongo.image") ?: error("staygate.mongo.image 시스템 속성이 없습니다 (Gradle로 실행)"),
        ).withReplicaSet()

        private lateinit var client: MongoClient
        private const val DB = "staygate"

        @BeforeAll
        @JvmStatic
        fun connect() {
            client = MongoClients.create(mongo.getReplicaSetUrl(DB))
        }

        @AfterAll
        @JvmStatic
        fun close() = client.close()
    }

    private val reservations get() = client.getDatabase(DB).getCollection("reservations")

    @BeforeEach
    fun 초기화() {
        reservations.drop()
        client.getDatabase(DB).createCollection("reservations")
        reservations.insertOne(Document("status", "CONFIRMED"))
    }

    @Test
    fun `스냅샷이 시작된 뒤의 쓰기는 같은 스냅샷 안에서 보이지 않는다`() {
        val (before, after) = SnapshotReader.read(client, DB) { ctx ->
            val col = ctx.database.getCollection("reservations")
            val before = col.countDocuments(ctx.session) // 첫 읽기에서 스냅샷 시점이 정해진다

            reservations.insertOne(Document("status", "CONFIRMED")) // 스냅샷 밖(다른 세션)의 쓰기

            before to col.countDocuments(ctx.session)
        }

        assertThat(before).isEqualTo(1)
        assertThat(after).isEqualTo(1)
        assertThat(reservations.countDocuments()).isEqualTo(2)
    }

    @Test
    fun `스냅샷 읽기가 끝나면 블록의 결과를 그대로 돌려준다`() {
        val report = SnapshotReader.read(client, DB) { ctx -> CheckRunner(emptyList()).run(ctx) }

        assertThat(report.exitCode).isEqualTo(0)
    }
}
