plugins {
    alias(libs.plugins.app)
    alias(libs.plugins.android)
    alias(libs.plugins.compose)
}

android {
    namespace = "local.health.phone"
    compileSdk = 36
    defaultConfig {
        applicationId = "local.health.phone"
        minSdk = 33
        targetSdk = 36
    }
    buildTypes { debug { applicationIdSuffix = ".debug" } }
    flavorDimensions += "provider"
    productFlavors {
        create("direct") {
            versionCode = 148
            versionName = "0.6.138"
            dimension = "provider"
            applicationIdSuffix = ".direct"
        }
    }
    sourceSets.getByName("main").java.srcDir(rootProject.file("core/document-ui/src"))
    buildFeatures { compose = true; buildConfig = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    add("directImplementation", project(":core:direct"))
    add("directCompileOnly", project(":core:transport"))
    implementation(project(":core:storage"))
    implementation(project(":core:protocol"))
    implementation(platform(libs.bom))
    implementation(libs.activity)
    implementation(libs.coroutines)
    implementation(project(":core:analytics"))
    implementation(libs.material)
    implementation(libs.preview)
}
