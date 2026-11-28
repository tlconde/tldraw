plugins {
    alias(libs.plugins.android.application) apply false
    // AGP 9 compiles Kotlin itself ("built-in Kotlin"). Declaring the Kotlin Gradle plugin here,
    // unapplied, only pins the Kotlin compiler version that AGP uses.
    alias(libs.plugins.kotlin.android) apply false
}
