plugins {
    alias(libs.plugins.application) apply false
    alias(libs.plugins.nav.safeargs) apply false
    id("com.android.library") version "9.3.2" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.2.10" apply false
}
