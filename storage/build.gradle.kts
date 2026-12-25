// SPDX-License-Identifier: GPL-3.0-only
plugins {
    id("com.android.library")
    // 2026-11-16 AGP 9 built-in Kotlin：org.jetbrains.kotlin.android 已移除。
    id("com.google.devtools.ksp")
}
android {
    namespace = "cn.vectory.shutterdown.storage"
    compileSdk { version = release(37) { minorApiLevel = 2 } }
    defaultConfig { minSdk = 34; testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner" }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
}
kotlin { jvmToolchain(21); compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
ksp { arg("room.schemaLocation", "$projectDir/schemas") }
dependencies {
    api(project(":core"))
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)
    implementation(libs.kotlinx.coroutines.android)
    testImplementation(libs.junit)
    // Host-side unit tests run the REAL schema + SQL triggers through Robolectric's SQLite shadows.
    testImplementation(libs.kotlinx.coroutines.test)
    // The upload integration test drives the REAL VaultRepository, whose suspend db.withTransaction only
    // works through Room's support/legacy open path — on the JVM that path needs real android.database
    // classes, which Robolectric provides (its SQLite shadows run a real native SQLite).
    testImplementation(libs.robolectric)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.room.testing)
}
