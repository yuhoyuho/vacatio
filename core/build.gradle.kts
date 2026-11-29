// 예약·재고·가격·객실배정·출입권한 도메인, API, outbox 워커, 대사, 운영자 API.
plugins {
    id("staygate.spring-app-conventions")
}

dependencies {
    implementation(project(":contracts"))
    implementation(libs.spring.boot.starter.data.mongodb)
    implementation(libs.spring.boot.starter.data.redis)
    implementation(libs.spring.boot.starter.validation)
    implementation(libs.spring.boot.starter.batch.data.mongodb)

    testImplementation(libs.spring.boot.starter.data.mongodb.test)
    testImplementation(libs.spring.boot.starter.data.redis.test)
    testImplementation(libs.spring.boot.starter.batch.data.mongodb.test)
    testImplementation(libs.spring.boot.testcontainers)
    testImplementation(libs.testcontainers.junit.jupiter)
    testImplementation(libs.testcontainers.mongodb)
    // 동시성 테스트의 최종 판정을 독립 검사기로 한다. 방향이 core 테스트 → checker라 checker의 독립성은 유지된다 (ADR 0007-6)
    testImplementation(project(":checker"))
    // 전달 테스트는 실제 시뮬레이터를 같은 JVM에 띄워 실제 HTTP로 검증한다 (ADR 0008-5)
    testImplementation(project(":channel-simulator"))
    testImplementation(project(":doorlock-simulator"))
}
