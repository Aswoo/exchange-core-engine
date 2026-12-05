plugins {
    kotlin("jvm") version "2.0.21" apply false
}

// 모든 모듈 공통 설정. 모듈별 의존은 각 build.gradle.kts에서 정한다.
subprojects {
    apply(plugin = "org.jetbrains.kotlin.jvm")

    group = "io.github.aswoo.exchange"
    version = "0.0.1"

    repositories {
        mavenCentral()
    }

    extensions.configure<org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension> {
        jvmToolchain(21)
    }

    dependencies {
        "testImplementation"("org.jetbrains.kotlin:kotlin-test-junit5")
        "testRuntimeOnly"("org.junit.platform:junit-platform-launcher")
    }

    tasks.withType<Test> {
        useJUnitPlatform()
    }
}
