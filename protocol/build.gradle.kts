// ── :protocol 共享模块 ──
// LabLink v3.1 协议核心（纯 Kotlin JVM，零 Android 依赖）。
// 设计基准：docs/lablink-protocol-design.md（§3 先行研究：yamux 线格式 / RFC 8831 QoS / smux keepalive）。
// 双端 phone-app 与 RokidLink 都依赖本模块 —— 协议行为漂移 = 一处修复两端生效，
// 根治 LinkProtocol/AiChannel 双份逐字节副本靠门禁守护的历史问题。
plugins {
    // 版本由根工程 build.gradle.kts 统一声明（apply false + classpath），此处不带版本
    kotlin("jvm")
}

java {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_11)
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
}

tasks.test {
    testLogging {
        events("failed", "skipped")
        showStandardStreams = false
    }
}
