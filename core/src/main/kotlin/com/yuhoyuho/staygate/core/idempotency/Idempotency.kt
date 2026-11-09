package com.yuhoyuho.staygate.core.idempotency

import com.mongodb.client.model.IndexModel
import com.mongodb.client.model.IndexOptions
import com.mongodb.client.model.Indexes
import com.yuhoyuho.staygate.core.common.mongo.CollectionSpec
import io.micrometer.core.instrument.MeterRegistry
import org.slf4j.LoggerFactory
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.data.annotation.Id
import org.springframework.data.mongodb.core.MongoTemplate
import org.springframework.data.mongodb.core.mapping.Document
import org.springframework.data.mongodb.core.query.Criteria
import org.springframework.data.mongodb.core.query.Query
import org.springframework.data.mongodb.core.query.Update
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.stereotype.Component
import tools.jackson.databind.json.JsonMapper
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.util.HexFormat
import java.util.concurrent.TimeUnit

/**
 * 요청 내용 해시 (구현 명세 5.5). 필드 이름순으로 `이름:길이:값;`을 이어 붙여 SHA-256.
 * 길이를 앞에 붙이므로 값에 구분자를 넣어 다른 요청과 같은 해시를 만들 수 없다. null은 길이 -1.
 */
object RequestHasher {
    fun hash(fields: Map<String, Any?>): String {
        val canonical = fields.toSortedMap().entries.joinToString("") { (name, value) ->
            val text = value?.toString()
            "$name:${text?.length ?: -1}:${text ?: ""};"
        }
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8)))
    }
}

/**
 * 멱등 응답 기록 (PLAN 5.3). 업무 변경과 **같은 트랜잭션**에서 삽입·완료하므로 커밋된 기록은 항상 응답을 갖는다.
 * IN_PROGRESS 상태는 없다. 7일 후 TTL로 지워지고, 그 뒤 중복 생성은 예약의 생성 키 인덱스가 막는다.
 * 업무 오류(409·404·422)는 트랜잭션이 abort되므로 기록도 남지 않는다 (ADR 0007-5).
 */
@Document(IdempotencyRecord.COLLECTION)
data class IdempotencyRecord(
    @Id val id: String? = null,
    val scope: String,
    val key: String,
    val requestHash: String,
    val responseStatus: Int? = null,
    val responseBody: String? = null,
    val resultRef: String? = null,
    val createdAt: Instant,
) {
    companion object {
        const val COLLECTION = "idempotency_records"
    }
}

@Configuration(proxyBeanMethods = false)
class IdempotencySchema {
    @Bean
    fun idempotencyRecordsSpec() = CollectionSpec(
        IdempotencyRecord.COLLECTION,
        listOf(
            IndexModel(Indexes.ascending("scope", "key"), IndexOptions().name("scope_key").unique(true)),
            IndexModel(Indexes.ascending("createdAt"), IndexOptions().name("ttl_created_at").expireAfter(7L, TimeUnit.DAYS)),
        ),
    )
}

@Component
class IdempotencyStore(private val mongoTemplate: MongoTemplate) {

    /** 트랜잭션 안에서 가장 먼저 부른다. 같은 키가 이미 커밋돼 있으면 DuplicateKeyException, 진행 중이면 WriteConflict. */
    fun begin(scope: String, key: String, requestHash: String, at: Instant) {
        mongoTemplate.insert(IdempotencyRecord(scope = scope, key = key, requestHash = requestHash, createdAt = at))
    }

    fun complete(scope: String, key: String, status: Int, body: String, resultRef: String) {
        mongoTemplate.updateFirst(
            byKey(scope, key),
            Update().set("responseStatus", status).set("responseBody", body).set("resultRef", resultRef),
            IdempotencyRecord::class.java,
        )
    }

    fun find(scope: String, key: String): IdempotencyRecord? = mongoTemplate.findOne(byKey(scope, key), IdempotencyRecord::class.java)

    private fun byKey(scope: String, key: String) = Query(Criteria.where("scope").`is`(scope).and("key").`is`(key))
}

data class CachedResponse(val requestHash: String, val status: Int, val body: String)

/**
 * Redis 응답 캐시 (빠른 경로 전용, ADR 0001). 정합성 책임이 없으므로 모든 실패를 삼키고 지표만 남긴다.
 * 커밋이 끝난 응답만 넣는다 (롤백된 결과를 캐시하면 안 된다).
 */
@Component
class IdempotencyCache(
    private val redis: StringRedisTemplate,
    private val json: JsonMapper,
    private val meterRegistry: MeterRegistry,
) {
    fun get(scope: String, key: String): CachedResponse? = try {
        redis.opsForValue().get(redisKey(scope, key))
            ?.let { json.readValue(it, CachedResponse::class.java) }
            .also { count(if (it == null) "miss" else "hit") }
    } catch (e: Exception) {
        count("error")
        log.warn("멱등 캐시 조회 실패 (Mongo 경로로 계속) scope={} key={}: {}", scope, key, e.toString())
        null
    }

    fun put(scope: String, key: String, response: CachedResponse) {
        try {
            redis.opsForValue().set(redisKey(scope, key), json.writeValueAsString(response), TTL)
        } catch (e: Exception) {
            count("error")
            log.warn("멱등 캐시 저장 실패 scope={} key={}: {}", scope, key, e.toString())
        }
    }

    private fun count(result: String) = meterRegistry.counter("staygate.idempotency.cache", "result", result).increment()

    /**
     * 범위와 키를 해시로 묶는다. `idem:$scope:$key`처럼 이어 붙이면 구분자(`:`)가 섞인 서로 다른 (클라이언트, 키)가
     * 같은 Redis 키가 되어 남의 응답을 받는다. 요청 해시는 클라이언트·키를 담지 않아 이를 막지 못한다.
     */
    internal fun redisKey(scope: String, key: String) = "idem:" + RequestHasher.hash(mapOf("scope" to scope, "key" to key))

    private companion object {
        val TTL: Duration = Duration.ofMinutes(5)
        val log = LoggerFactory.getLogger(IdempotencyCache::class.java)
    }
}
