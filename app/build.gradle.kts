plugins {
    id("com.android.application")
}

// Both version fields follow the repository history so every pushed commit gets a unique,
// increasing version. The GitHub workflow checks out the full history for this count.
val commitCount = providers.exec {
    commandLine("git", "rev-list", "--count", "HEAD")
    isIgnoreExitValue = true
}.standardOutput.asText.map { output -> output.trim().toIntOrNull() ?: 1 }.get().coerceAtLeast(1)

abstract class CopyLicenseAsset : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val licenseFile: RegularFileProperty

    @get:OutputDirectory
    abstract val assetsDirectory: DirectoryProperty

    @TaskAction
    fun copyLicense() {
        licenseFile.get().asFile.copyTo(assetsDirectory.file("LICENSE").get().asFile, overwrite = true)
    }
}

android {
    namespace = "io.github.aetherpx.hypertorch"
    compileSdk = 37
    buildToolsVersion = "36.0.0"

    // Keep dexlib's redistribution notices alongside HyperTorch's own assets/LICENSE.
    packaging.resources.excludes.remove("/LICENSE")

    defaultConfig {
        applicationId = "io.github.aetherpx.hypertorch"
        minSdk = 33
        targetSdk = 36
        versionCode = commitCount
        versionName = "1.3.$commitCount"
    }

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

androidComponents.onVariants { variant ->
    val copyLicense = tasks.register<CopyLicenseAsset>("copy${variant.name.replaceFirstChar(Char::uppercaseChar)}License") {
        licenseFile.set(rootProject.layout.projectDirectory.file("LICENSE"))
    }
    variant.sources.assets?.addGeneratedSourceDirectory(copyLicense, CopyLicenseAsset::assetsDirectory)
}

dependencies {
    compileOnly("io.github.libxposed:api:102.0.0")
    implementation("io.github.libxposed:service:102.0.0")
    implementation("com.android.tools.smali:smali-dexlib2:3.0.10")
    testImplementation("com.android.tools.smali:smali:3.0.10")
    testImplementation("junit:junit:4.13.2")
}
