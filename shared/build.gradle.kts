import org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.plugin.KotlinPlatformType

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.compose.multiplatform)
    alias(libs.plugins.android.kotlin.multiplatform.library)
    alias(libs.plugins.sqldelight)
}
kotlin {
    compilerOptions { optIn.add("kotlin.time.ExperimentalTime") }
    android {
        namespace = "io.github.binoverfl0w.zencampus.shared"
        compileSdk {
            version = release(37) {
                minorApiLevel = 2
            }
        }
        minSdk = 26
        compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
        androidResources { enable = true }
    }
    jvm { compilerOptions { jvmTarget.set(JvmTarget.JVM_17) } }
    listOf(iosArm64(), iosSimulatorArm64()).forEach { target ->
        target.binaries.framework {
            baseName = "ZenShared"
            isStatic = true
            // Line tables in release builds too, so the dSYM can name the Kotlin function and line of a crash.
            freeCompilerArgs += "-Xadd-light-debug=enable"
        }
    }
    // Android and desktop are both JVMs: files, hashing and the crash handler are written once in jvmCommonMain.
    @OptIn(ExperimentalKotlinGradlePluginApi::class)
    applyDefaultHierarchyTemplate {
        common {
            group("jvmCommon") {
                withCompilations { it.target.platformType == KotlinPlatformType.androidJvm }
                withJvm()
            }
        }
    }
    sourceSets {
        commonMain.dependencies {
            implementation(libs.compose.runtime)
            implementation(libs.compose.foundation)
            implementation(libs.compose.material3)
            implementation(libs.compose.ui)
            implementation(libs.compose.components.resources)
            implementation(libs.coroutines.core)
            implementation(libs.serialization.json)
            api(libs.datetime)
            implementation(libs.ktor.core)
            implementation(libs.sql.runtime)
            implementation("com.fleeksoft.ksoup:ksoup:0.2.5")
            implementation(libs.sql.coroutines)
        }
        androidMain.dependencies {
            implementation(libs.ktor.okhttp)
            implementation(libs.sql.android)
        }
        iosMain.dependencies {
            implementation(libs.sql.native)
            implementation(libs.ktor.darwin)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.coroutines.test)
            implementation(libs.ktor.mock)
        }
        jvmTest.dependencies { implementation(libs.sql.jvm) }
    }
}
compose.resources {
    packageOfResClass = "io.github.binoverfl0w.zencampus.resources"
}
sqldelight {
    databases {
        create("CampusDatabase") {
            packageName.set("io.github.binoverfl0w.zencampus.db")
            schemaOutputDirectory.set(file("src/commonMain/sqldelight/databases"))
            verifyMigrations.set(true)
        }
    }
}
