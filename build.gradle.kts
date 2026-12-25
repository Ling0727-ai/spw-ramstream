import com.xuncorp.spw.workshop.gradle.PluginPermission

plugins {
    id("java-library")
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.kapt)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.spw.workshop)
}

group = "com.ramstream"
version = "0.1.0-poc"

java {
    sourceCompatibility = JavaVersion.VERSION_25
    targetCompatibility = JavaVersion.VERSION_25
}

kotlin {
    jvmToolchain(25)
}

spmod {
    PluginClass = "com.ramstream.MainPlugin"
    PluginId = "com.ramstream.spw-ramstream"
    PluginVersion = "0.1.0-poc"
    PluginProvider = "spw-ramstream"
    PluginName = "Salt RAMStream"
    PluginDescription = "Network audio streaming with chunked in-memory cache and loopback HTTP Range proxy."
    PluginHasConfig = true
    PluginPermissions = listOf(PluginPermission.CLASS_TRANSFORM)
}

dependencies {
    // 宿主环境提供 SPW API、Kotlin 标准库与 Compose Desktop，避免重复打进插件包
    compileOnly(kotlin("stdlib"))
    compileOnly(libs.spw.workshop.api)
    kapt(libs.spw.workshop.api)
    compileOnly("org.jetbrains.compose.runtime:runtime-desktop:1.12.2")
    compileOnly("org.jetbrains.compose.foundation:foundation-desktop:1.12.2")
    compileOnly("org.jetbrains.compose.ui:ui-desktop:1.12.2")

    // HTTP(S) / WebDAV 客户端（复用连接池，排除已由宿主提供的 kotlin-stdlib）
    implementation(libs.okhttp) {
        exclude(group = "org.jetbrains.kotlin")
    }

    // SMB2/3 客户端（支持 File.read(buf, fileOffset) 随机偏移读）
    implementation(libs.smbj)

    // QuickJS4J 纯 Java 字节码引擎（零 native DLL，完整 ES2020 / async-await）
    implementation(libs.quickjs4j)

    testImplementation(platform("org.junit:junit-bom:5.11.4"))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test {
    useJUnitPlatform()
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    options.compilerArgs.addAll(listOf("-Xlint:all", "-Werror"))
}
