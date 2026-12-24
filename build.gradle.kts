// Top-level build file where you can add configuration options common to all sub-projects/modules.
plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.kotlin.android) apply false
    alias(libs.plugins.ksp) apply false
    alias(libs.plugins.detekt)
}

// One task reads the Kotlin source of every module. It runs without type resolution, because the
// Kotlin compiler inside detekt is older than the one that builds the app.
detekt {
    source.setFrom("app/src", "apitester/src", "plugin-contract/src", "todo-plugin/src")
    config.setFrom("config/detekt/detekt.yml")
    baseline = file("config/detekt/baseline.xml")
}
