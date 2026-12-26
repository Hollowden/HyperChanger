// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright 2026 btm_m

buildscript {
    dependencies {
        // AGP 9.2.1 启用内置 Kotlin，显式对齐 kotlin-gradle-plugin 到 2.4.21 以与 Glasmio 0.1.7 保持同版本
        classpath("org.jetbrains.kotlin:kotlin-gradle-plugin:2.4.21")
    }
}

plugins {
    id("com.android.application") version "9.2.1" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.4.21" apply false
}
