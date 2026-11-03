// 실행 가능한 Spring Boot 앱(core, 시뮬레이터) 공통: MVC, actuator, Prometheus 지표.
plugins {
    id("staygate.kotlin-conventions")
    id("org.jetbrains.kotlin.plugin.spring")
    id("org.springframework.boot")
}

val libs = the<VersionCatalogsExtension>().named("libs")
fun lib(alias: String) = libs.findLibrary(alias).get()

dependencies {
    "implementation"(lib("spring-boot-starter-webmvc"))
    "implementation"(lib("spring-boot-starter-actuator"))
    "implementation"(lib("kotlin-reflect"))
    "implementation"(lib("jackson-module-kotlin"))
    "runtimeOnly"(lib("micrometer-registry-prometheus"))

    "testImplementation"(lib("spring-boot-starter-webmvc-test"))
    "testImplementation"(lib("spring-boot-starter-actuator-test"))
}
