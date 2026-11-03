// 모든 Kotlin 모듈 공통: JDK 21 toolchain, 컴파일 옵션, Spring Boot BOM 기반 버전 정렬, 테스트 도구.
plugins {
    id("org.jetbrains.kotlin.jvm")
}

val libs = the<VersionCatalogsExtension>().named("libs")
fun lib(alias: String) = libs.findLibrary(alias).get()

group = "com.yuhoyuho.staygate"
version = "0.0.1-SNAPSHOT"

kotlin {
    jvmToolchain(21)
    compilerOptions {
        freeCompilerArgs.addAll("-Xjsr305=strict", "-Xannotation-default-target=param-property")
    }
}

dependencies {
    // Spring 의존성이 없는 모듈(contracts, checker)도 같은 BOM으로 버전을 맞춘다.
    "implementation"(platform(lib("spring-boot-dependencies")))

    "testImplementation"(lib("kotlin-test-junit5"))
    "testImplementation"(lib("assertj-core"))
    "testImplementation"(lib("mockk"))
    "testRuntimeOnly"(lib("junit-platform-launcher"))
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
}
