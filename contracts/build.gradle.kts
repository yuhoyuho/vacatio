// core와 시뮬레이터가 공유하는 가상 연동 계약(DTO·이벤트 스키마). Spring 의존성 없음.
plugins {
    id("staygate.kotlin-conventions")
}

dependencies {
    // 계약 DTO가 core·시뮬레이터의 Jackson으로 왕복하는지 테스트에서만 확인한다 (본 코드는 Jackson에 의존하지 않는다)
    testImplementation(libs.jackson.module.kotlin)
}
