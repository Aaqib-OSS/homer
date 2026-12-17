plugins {
    id("buildsrc.convention.kotlin-jvm")
    // The wire-format DTOs serialize with kotlinx.serialization, exactly as they do in :app.
    alias(libs.plugins.kotlinPluginSerialization)
    // The moved transfer tests share the host-capability probes with :app (ADR-0119).
    `java-test-fixtures`
}

dependencies {
    // The protocol's own JSON and the tar code; nothing here may reach a server-only dependency (ADR-0119).
    implementation(libs.kotlinxSerialization)
    implementation(libs.commonsCompress)
    // commons-compress's own commons-codec/commons-io/commons-lang3, declared here at the versions
    // :app resolves through kubernetes-client: alone, the module would drag older ones in (ADR-0115).
    implementation(libs.commonsCodec)
    implementation(libs.commonsIo)
    implementation(libs.commonsLang3)
    implementation(libs.slf4jApi)

    testImplementation(libs.bundles.testing)
    // Property-based tests run kotest-property inside a plain JUnit test, as in :app.
    testImplementation(libs.kotestProperty)
    // Tests assert on log events through logback's ListAppender, so the test runtime needs a
    // real backend; the module itself declares no binding.
    testImplementation(libs.logbackClassic)

    testFixturesImplementation(libs.junitJupiter)
}

// The dumpability hardening makes an FFM downcall to prctl; without this the JDK warns on the restricted method.
tasks.test {
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    // Dumpability.harden() is process-wide: a class calling it would make every later class's same-uid
    // /proc read fail with EPERM, so one class per JVM.
    forkEvery = 1
}
