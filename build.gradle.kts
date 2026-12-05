import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinAndroidProjectExtension
import org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension
import ru.vyarus.gradle.plugin.animalsniffer.AnimalSnifferExtension

plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.android) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.animalsniffer) apply false
}

val catalog = libs

subprojects {
    // 纯 JVM 模块（协议核心）：产出 Java 11 字节码，测试用 JUnit 4。
    plugins.withId("org.jetbrains.kotlin.jvm") {
        extensions.configure<JavaPluginExtension> {
            sourceCompatibility = JavaVersion.VERSION_11
            targetCompatibility = JavaVersion.VERSION_11
        }
        extensions.configure<KotlinJvmProjectExtension> {
            compilerOptions.jvmTarget.set(JvmTarget.JVM_11)
        }
        tasks.withType<Test>().configureEach { useJUnit() }
        dependencies { "testImplementation"(catalog.kotlin.test) }
    }

    // 协议核心要跑在安卓 4.1（API 16）的车机上：用安卓 API 16 签名检查主代码，
    // 防止误用老安卓上没有的 JDK 接口/类（例如 java.util.Base64、java.time、HexFormat、
    // javax.crypto.spec.GCMParameterSpec、Cipher.updateAAD）。
    // 这里必须跟 libs.versions.toml 的 minSdk 对齐：minSdk 改了签名档也要跟着改，否则检查是假的
    // （android4 分支之前挂的是 API 23 的档，4.2 车机上的 GCMParameterSpec 崩溃就是这么漏过去的）。
    plugins.withId("ru.vyarus.animalsniffer") {
        extensions.configure<AnimalSnifferExtension> {
            sourceSets = listOf(the<SourceSetContainer>()["main"])
        }
        dependencies {
            "signature"(variantOf(catalog.android.api16.signature) { artifactType("signature") })
        }
    }

    plugins.withId("org.jetbrains.kotlin.android") {
        extensions.configure<KotlinAndroidProjectExtension> {
            compilerOptions.jvmTarget.set(JvmTarget.JVM_11)
        }
    }
}
