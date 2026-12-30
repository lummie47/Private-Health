plugins {
    alias(libs.plugins.library)
    alias(libs.plugins.android)
}
android {
    namespace = "local.health.storage"
    compileSdk = 36
    defaultConfig { minSdk = 33 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
dependencies { api(project(":core:vault")) }
