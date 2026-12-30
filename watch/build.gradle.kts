import java.util.Properties

plugins {
    alias(libs.plugins.app)
    alias(libs.plugins.android)
    alias(libs.plugins.compose)
}
val migrationPins = Properties().apply {
    val pins = rootProject.file("private/watch-migration.properties")
    if (pins.isFile) pins.inputStream().use { load(it) }
}
fun migrationPin(role: String): String = migrationPins.getProperty(role, "").also {
    require(it.isEmpty() || it.matches(Regex("[a-f0-9]{64}")))
}

android {
    namespace = "local.health.watch"
    compileSdk = 36
    defaultConfig {
        applicationId = "local.health.watch"
        minSdk = 33
        targetSdk = 36
        manifestPlaceholders["watchRecipient"] = migrationPin("recipient").ifEmpty { "0".repeat(64) }.uppercase()
        buildConfigField("String", "LEGACY_PIN", "\"${migrationPin("source")}\"")
        buildConfigField("String", "OWNER_PIN", "\"${migrationPin("recipient")}\"")
    }
    buildTypes { debug { applicationIdSuffix = ".debug" } }
    flavorDimensions += "provider"
    productFlavors {
        create("direct") {
            versionCode = 145
            versionName = "0.3.140"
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
    implementation(project(":core:storage"))
    implementation(project(":core:round-ui"))
    implementation(project(":core:protocol"))
    implementation(platform(libs.bom))
    implementation(libs.activity)
    implementation(libs.coroutines)
    implementation(libs.wear)
    implementation(libs.services)
    implementation(libs.complication)
}
