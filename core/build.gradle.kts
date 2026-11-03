// 예약·재고·가격·객실배정·출입권한 도메인, API, outbox 워커, 대사, 운영자 API.
plugins {
    id("staygate.spring-app-conventions")
}

dependencies {
    implementation(project(":contracts"))
    implementation(libs.spring.boot.starter.data.mongodb)
    implementation(libs.spring.boot.starter.data.redis)
    implementation(libs.spring.boot.starter.validation)

    testImplementation(libs.spring.boot.starter.data.mongodb.test)
    testImplementation(libs.spring.boot.starter.data.redis.test)
    testImplementation(libs.spring.boot.testcontainers)
    testImplementation(libs.testcontainers.junit.jupiter)
    testImplementation(libs.testcontainers.mongodb)
}
