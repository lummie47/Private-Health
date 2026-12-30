plugins { alias(libs.plugins.library) }
android {
    namespace = "local.health.direct"
    compileSdk = 36
    buildFeatures { buildConfig = true }
    defaultConfig { minSdk = 33 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
dependencies {
    implementation(project(":core:round-ui"))
    implementation(project(":core:transport"))
    implementation(project(":core:vault"))
}
