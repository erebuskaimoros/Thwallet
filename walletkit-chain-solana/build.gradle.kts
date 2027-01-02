plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.jetbrains.kotlin.serialization)
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

android {
    namespace = "io.horizontalsystems.walletkit.chain.solana"
    compileSdk = libs.versions.compileSdk.get().toInt()

    defaultConfig {
        minSdk = libs.versions.minSdk.get().toInt()
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
    }
}

dependencies {
    api(project(":walletkit"))

    api(libs.kit.solana)

    // Match the instruction types exposed by the pinned kit on its runtime classpath.
    implementation("com.github.metaplex-foundation.SolanaKT:solana:1.2")

    testImplementation(libs.junit)
    testImplementation("org.sol4k:sol4k:0.5.16")
    testImplementation("net.java.dev.jna:jna:${libs.versions.jna.get()}")
}

// Forward -PupdateParityFixture=true to the test JVM so ChainBehaviorParityTest can
// regenerate its golden fixture (see docs/Walletkit-Modularization-Plan.md).
tasks.withType<Test>().configureEach {
    providers.gradleProperty("mpcNativeDir").orNull?.let { systemProperty("jna.library.path", it) }
    systemProperty(
        "updateParityFixture",
        providers.gradleProperty("updateParityFixture").getOrElse("false")
    )
}
