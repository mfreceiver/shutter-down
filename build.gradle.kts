// SPDX-License-Identifier: GPL-3.0-only
plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    // kotlin-android removed 2026-11-16: AGP 9 built-in Kotlin (org.jetbrains.kotlin.android deprecated).
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.ksp) apply false
}
