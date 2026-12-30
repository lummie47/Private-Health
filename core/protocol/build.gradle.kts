plugins { alias(libs.plugins.jvm) }
kotlin { jvmToolchain(17) }
dependencies {
    implementation(project(":core:model"))
    testImplementation(libs.junit)
}
