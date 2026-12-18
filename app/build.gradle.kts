plugins {
    id("com.android.application")
}

// Both version fields follow the repository history so every pushed commit gets a unique,
// increasing version. The GitHub workflow checks out the full history for this count.
val commitCount = providers.exec {
    commandLine("git", "rev-list", "--count", "HEAD")
    isIgnoreExitValue = true
}.standardOutput.asText.map { output -> output.trim().toIntOrNull() ?: 1 }.get().coerceAtLeast(1)

android {
    namespace = "io.github.aetherpx.hypertorch"
    compileSdk = 37
    buildToolsVersion = "36.0.0"

    defaultConfig {
        applicationId = "io.github.aetherpx.hypertorch"
        minSdk = 33
        targetSdk = 36
        versionCode = commitCount
        versionName = "1.3.$commitCount"
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
    }

    packaging.resources.excludes += listOf(
        // DexKit is a Kotlin library; these compiler metadata files are not needed at runtime.
        "/kotlin/**",
        "/META-INF/*.kotlin_module",
    )

    val releaseSigning = providers.environmentVariable("HYPEROSTORCH_KEYSTORE").orNull?.let { path ->
        signingConfigs.create("release") {
            storeFile = file(path)
            storeType = "PKCS12"
            keyAlias = "hyperostorch"
            storePassword = providers.environmentVariable("HYPEROSTORCH_KEYSTORE_PASSWORD").get()
            keyPassword = storePassword
            enableV3Signing = true
        }
    }

    buildTypes {
        release {
            signingConfig = releaseSigning
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    compileOnly("io.github.libxposed:api:102.0.0")
    implementation("io.github.libxposed:service:102.0.0")
    implementation("org.luckypray:dexkit:2.3.1")
    testImplementation("com.android.tools.smali:smali:3.0.10")
    testImplementation("junit:junit:4.13.2")
}

tasks.withType<Test>().configureEach {
    providers.systemProperty("dexkit.library.path")
        .orElse(providers.environmentVariable("DEXKIT_LIBRARY_PATH"))
        .orNull?.let { systemProperty("dexkit.library.path", it) }
}
