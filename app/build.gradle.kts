// SPDX-License-Identifier: GPL-3.0-only
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    // 2026-11-16 AGP 9 built-in Kotlin：org.jetbrains.kotlin.android 已移除（AGP 内置 Kotlin 编译）。
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "cn.vectory.shutterdown"
    compileSdk { version = release(37) { minorApiLevel = 2 } }
    defaultConfig {
        applicationId = "cn.vectory.shutterdown"
        minSdk = 34
        targetSdk = 34
        versionCode = 65
        versionName = "0.14.1"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
        release {
            // 2026-11-04：发版 APK 仅 arm64-v8a（仅面向真机）。
            // 放 release 块（而非 defaultConfig/splits）以保持 debug 构建全 ABI 不受限。
            ndk { abiFilters += "arm64-v8a" }
            // R8 shrinking: 55.4MB APK was dominated by unshrunk DEX (unused extended icons) and packed resources.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            // Release signing from untracked keystore.properties (release.keystore, both gitignored).
            val keystoreProps = rootProject.file("keystore.properties")
            if (keystoreProps.exists()) {
                val props = Properties().apply { keystoreProps.inputStream().use { load(it) } }
                signingConfig = signingConfigs.create("release") {
                    storeFile = rootProject.file(props.getProperty("storeFile"))
                    storePassword = props.getProperty("storePassword")
                    keyAlias = props.getProperty("keyAlias")
                    keyPassword = props.getProperty("keyPassword")
                }
            }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    // buildConfig: Settings「关于」节读取 BuildConfig.VERSION_NAME（2026-11-03 UI 调整第 4 项）。
    buildFeatures { compose = true; buildConfig = true }
    testOptions {
        unitTests { isIncludeAndroidResources = true }
    }
    // Dependency originals are also carried verbatim under assets/licenses; do not silently discard notices.
    packaging {
        resources.merges += setOf("META-INF/LICENSE*", "META-INF/NOTICE*")
        // BouncyCastle PQC picnic tables (pulled in transitively via smbj) are unused at runtime; drop to save ~1.2MB.
        resources.excludes += setOf("org/bouncycastle/pqc/**/*.bin.properties")
    }
    lint { abortOnError = true }
}

kotlin {
    jvmToolchain(21)
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

// Developer-only inventory: exact resolved debug runtime artifacts, never a claim about catalog-only candidates.
tasks.register("writeDebugLicenseInventory") {
    group = "verification"
    description = "Write resolved debug runtime artifact coordinates and local inputs for attribution refresh"
    val report = layout.buildDirectory.file("reports/licenses/debug-runtime-inputs.tsv")
    val runtimeArtifacts = providers.provider {
        configurations.getByName("debugRuntimeClasspath").incoming.artifactView {
            componentFilter { it is org.gradle.api.artifacts.component.ModuleComponentIdentifier }
        }.artifacts
    }
    inputs.files(runtimeArtifacts.map { it.artifactFiles })
        .withPropertyName("resolvedExternalRuntimeArtifacts")
        .withPathSensitivity(org.gradle.api.tasks.PathSensitivity.NONE)
    inputs.property("resolvedExternalRuntimeCoordinates", runtimeArtifacts.map { collection ->
        collection.artifacts.map {
            val id = it.id.componentIdentifier as org.gradle.api.artifacts.component.ModuleComponentIdentifier
            "${id.group}:${id.module}:${id.version}"
        }.distinct().sorted()
    })
    outputs.file(report)
    doLast {
        val lines = runtimeArtifacts.get().artifacts.map {
            val id = it.id.componentIdentifier as org.gradle.api.artifacts.component.ModuleComponentIdentifier
            "${id.group}:${id.module}:${id.version}\t${it.file.absolutePath}"
        }.sorted()
        report.get().asFile.apply { parentFile.mkdirs(); writeText(lines.joinToString("\n", postfix = "\n")) }
    }
}

dependencies {
    implementation(project(":core"))
    implementation(project(":storage"))
    implementation(project(":platform"))
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.fragment.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.material3)
    // material-icons-extended removed 2026-11: ~10.9MB of unused DEX; sources now use only core icons.
    // 2026-11-01: material-icons-core re-added explicitly (BOM-managed version) — material3 no longer ships icons.
    implementation(libs.androidx.compose.material.icons.core)
    // Minimal introduction (2026-11): navigation-compose + coil-compose (compose core only; no coil network/video). UI wiring is the next work package.
    implementation(libs.androidx.navigation.compose)
    implementation(libs.coil.compose)
    // 2026-11-16 液态玻璃：GlassSurface 真实 backdrop blur（LayerBackdrop + RenderEffect blur）。
    // Apache-2.0，见 THIRD_PARTY_NOTICES.md；仅此一个新增依赖。
    implementation(libs.kyant.backdrop)
    implementation(libs.kotlinx.coroutines.android)
    debugImplementation(libs.androidx.compose.ui.tooling)
    debugImplementation(libs.androidx.compose.ui.tooling.preview)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.test.runner)
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.compose.ui.test.junit4)
    testImplementation(libs.androidx.compose.ui.test.manifest)
}
