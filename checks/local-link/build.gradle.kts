plugins { alias(libs.plugins.jvm) }
kotlin { jvmToolchain(17) }
val passiveForTest by tasks.registering(Sync::class) {
    from("../../watch/src/main/java") {
        include("local/health/watch/PassiveAccess.kt","local/health/watch/PassiveBoot.kt",
            "local/health/watch/GapNotice.kt","local/health/watch/PassiveCollector.kt")
    }
    into(layout.buildDirectory.dir("generated/passive-test"))
}
kotlin.sourceSets.named("test") {
    kotlin.srcDir(passiveForTest)
}
dependencies {
    testImplementation(libs.junit)
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm:1.10.2")
    testImplementation(project(":core:model"))
    testImplementation(project(":core:protocol"))
    testRuntimeOnly(libs.trialSqlite)
}
// Compile the actual Android-independent sources against the JDK TLS provider.
sourceSets.named("test") {
    java {
        srcDir("../../core/vault/src/main/java")
        srcDir("../../core/transport/src/main/java")
        srcDir("../../core/direct/src/main/java")
        include("local/health/direct/RunPlan.java", "local/health/storage/SyncSession.java", "local/health/link/SecurePipe.java",
            "local/health/link/QueueFlow.java")
    }
}

// Run the Android callback fixture outside the application class path. Only the local
// test runner sees the substitute Bluetooth classes and temporary JVM certificates.
val radioRuntime = sourceSets.named("test").map { it.runtimeClasspath }
tasks.register<Exec>("radioQueueTest") {
    dependsOn(tasks.testClasses)
    workingDir(rootDir)
    commandLine("bash","scripts/test-gatt.sh","--queue")
    doFirst { args(radioRuntime.get().asPath) }
}
