package com.yuhoyuho.staygate.core.support

import com.mongodb.client.MongoClient
import com.yuhoyuho.staygate.checker.Check
import com.yuhoyuho.staygate.checker.CheckRunner
import com.yuhoyuho.staygate.checker.Report
import com.yuhoyuho.staygate.checker.SnapshotReader
import com.yuhoyuho.staygate.checker.consistencyChecks
import org.springframework.data.mongodb.core.MongoTemplate

/**
 * 동시성 테스트의 마지막 판정: 앱 코드가 아니라 독립 검사기(checker 모듈)가 같은 DB를 같은 스냅샷에서 읽어 판정한다 (ADR 0007-6).
 * 앱 서비스·리포지토리를 거치지 않으므로 앱의 버그를 검사기가 같이 갖지 않는다.
 */
object IndependentChecker {
    /** [checks]: 기본은 전체. 재고 카운터를 직접 만든 테스트처럼 일부 불변식만 의미가 있을 때 고른다. */
    fun run(client: MongoClient, mongoTemplate: MongoTemplate, checks: List<Check> = consistencyChecks): Report =
        SnapshotReader.read(client, mongoTemplate.db.name) { CheckRunner(checks).run(it) }
}
