package com.yuhoyuho.staygate.core.common.mongo

import com.mongodb.client.model.IndexModel
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.SmartInitializingSingleton
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.data.mongodb.core.MongoTemplate
import org.springframework.stereotype.Component

/** 도메인마다 자기 컬렉션과 인덱스를 빈으로 선언한다. 인덱스 이름은 반드시 명시한다 (바뀌면 충돌로 바로 드러남). */
data class CollectionSpec(val name: String, val indexes: List<IndexModel> = emptyList())

/**
 * 앱 시작 시(싱글톤 생성 직후, 스케줄러·웹 요청 전) 컬렉션과 인덱스를 만든다.
 * - 트랜잭션 안에서는 컬렉션·인덱스를 만들지 않는다 (구현 명세 3절·8절).
 * - Spring Data auto-index-creation은 쓰지 않는다. partial·TTL 인덱스를 코드에서 명시적으로 관리한다.
 * - 여러 번 실행해도 같은 결과다. 같은 이름의 인덱스 옵션이 바뀌면 Mongo가 오류를 내 시작에 실패한다.
 * - `staygate.mongo.schema-init=false`면 끈다 (인프라 없이 도는 배선 테스트용).
 */
@Component
@ConditionalOnProperty(name = ["staygate.mongo.schema-init"], havingValue = "true", matchIfMissing = true)
class MongoSchemaInitializer(
    private val mongoTemplate: MongoTemplate,
    private val specs: ObjectProvider<CollectionSpec>,
) : SmartInitializingSingleton {

    override fun afterSingletonsInstantiated() = initialize()

    fun initialize() {
        specs.orderedStream().forEach { spec ->
            if (!mongoTemplate.collectionExists(spec.name)) mongoTemplate.createCollection(spec.name)
            if (spec.indexes.isNotEmpty()) mongoTemplate.getCollection(spec.name).createIndexes(spec.indexes)
            log.info("Mongo 스키마 준비 collection={} indexes={}", spec.name, spec.indexes.map { it.options.name })
        }
    }

    private companion object {
        val log = LoggerFactory.getLogger(MongoSchemaInitializer::class.java)
    }
}
