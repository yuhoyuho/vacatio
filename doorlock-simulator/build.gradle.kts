// 가짜 도어락 게이트웨이. 출입권한 발급·회수·조회와 장애 주입.
plugins {
    id("staygate.spring-app-conventions")
}

dependencies {
    implementation(project(":contracts"))
}
