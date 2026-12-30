plugins { alias(libs.plugins.jvm) }
kotlin { jvmToolchain(17) }
sourceSets.test { resources.srcDir(rootProject.file("fixtures/synthetic")) }
dependencies {
    implementation(project(":core:model"))
    testImplementation(libs.junit)
}
