plugins {
    alias(libs.plugins.library)
    alias(libs.plugins.android)
}
android {
    namespace = "local.health.vault"
    compileSdk = 36
    defaultConfig { minSdk = 33 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
dependencies {
    api(project(":core:model"))
    api(project(":core:protocol"))
    implementation(libs.sqlcipher)
    implementation(libs.sqlite)
}
