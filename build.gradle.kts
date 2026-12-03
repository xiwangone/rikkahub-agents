// Top-level build file where you can add configuration options common to all sub-projects/modules.
buildscript {
    configurations.all {
        // AGP（插件 classpath）传递带入旧版 bouncycastle，强制统一到安全版本
        resolutionStrategy.force(
            "org.bouncycastle:bcprov-jdk18on:1.87",
            "org.bouncycastle:bcpg-jdk18on:1.87",
            "org.bouncycastle:bcpkix-jdk18on:1.87",
            "org.bouncycastle:bcutil-jdk18on:1.87",
            // 插件 classpath 带入的 guava 命中 GHSA-xxph-c9ww-hj94，同样强制到修复版
            "com.google.guava:guava:33.7.2-jre",
        )
    }
}
plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.ksp) apply false
    alias(libs.plugins.android.test) apply false
}
