rootProject.name = "staygate"

include(
    "contracts",
    "core",
    "channel-simulator",
    "doorlock-simulator",
    "checker",
)

dependencyResolutionManagement {
    repositories {
        mavenCentral()
    }
}
