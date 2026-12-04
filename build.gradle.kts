import com.xuncorp.spw.workshop.gradle.PluginPermission
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("java-library")
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.jetbrains.compose)
    alias(libs.plugins.compose.compiler)
    id("com.xuncorp.spw.workshop") version "0.1.0-dev23"
}

group = "com.saltaudit.spw.audit"
version = "1.0.8"

java {
    sourceCompatibility = JavaVersion.VERSION_25
    targetCompatibility = JavaVersion.VERSION_25
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(25))
    }
}

kotlin {
    jvmToolchain(25)

    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_25)
        freeCompilerArgs.add("-jvm-default=no-compatibility")
    }
}

dependencies {
    compileOnly(kotlin("stdlib"))
    compileOnly(libs.spw.workshop.api) {
        isTransitive = false
    }
    compileOnly(libs.pf4j)
    compileOnly(libs.compose.desktop)
    compileOnly(libs.compose.foundation)
    compileOnly(libs.compose.ui)
    compileOnly(libs.kotlinx.coroutines.core)
    compileOnly(libs.kotlinx.coroutines.swing)
    compileOnly(libs.kotlinx.serialization.json)

    testImplementation(libs.junit)
    testImplementation(kotlin("test-junit"))
    testImplementation(libs.spw.workshop.api) {
        isTransitive = false
    }
    testImplementation(libs.pf4j)
    testImplementation(libs.kotlinx.coroutines.core)
    testImplementation(libs.compose.ui)
    testImplementation(libs.kotlinx.serialization.json)
}

configurations.runtimeClasspath {
    // SPW host already provides Kotlin stdlib, Coroutines, Serialization, Skiko, Compose, JNA, and Workshop API.
    exclude(group = "org.jetbrains.kotlin")
    exclude(group = "org.jetbrains.kotlinx")
    exclude(group = "org.jetbrains.skiko")
    exclude(group = "androidx.lifecycle")
    exclude(group = "org.jetbrains.androidx.lifecycle")
    exclude(group = "net.java.dev.jna")
    exclude(group = "org.pf4j")
    listOf("animation", "desktop", "foundation", "material", "material3", "runtime", "ui", "components")
        .forEach { component ->
            exclude(group = "org.jetbrains.compose.$component")
            exclude(group = "androidx.compose.$component")
        }
}

configurations.testCompileOnly {
    extendsFrom(configurations.compileOnly.get())
}

spmod {
    PluginClass = "com.saltaudit.spw.audit.MainPlugin"
    PluginId = "com.saltaudit.spw.audit"
    PluginName = "盐检 · SaltAudit"
    PluginDescription = "Salt Player for Windows 曲库体检与智能歌单插件：左侧栏原生嵌入、复用宿主 BASS 引擎的流式 FFT 真假无损鉴伪、多维查重与安全隔离、规则驱动智能动态歌单及 SPW 原生歌单实时同步"
    PluginVersion = project.version.toString()
    PluginProvider = "YYGKD (SaltAudit)"
    PluginHasConfig = true
    PluginOpenSourceUrl = "https://github.com/YYGKD/salt-audit-spw"
    PluginPermissions = listOf(
        PluginPermission.LIBRARY_READ,
        PluginPermission.KEY_BINDINGS,
        PluginPermission.CLASS_TRANSFORM
    )
}

tasks.withType<Test>().configureEach {
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    systemProperty("file.encoding", "UTF-8")
}
