plugins {
    id("com.android.application") version "8.9.2"
    id("org.jetbrains.kotlin.android") version "2.1.21"
    id("org.jetbrains.kotlin.plugin.compose") version "2.1.21"
}

val identity = groovy.json.JsonSlurper().parse(file("../builder/release.json")) as Map<*, *>
val privateBuild = providers.gradleProperty("qualification").orNull == "true"

if (privateBuild) layout.buildDirectory.set(layout.projectDirectory.dir("qualification/build"))

android {
    namespace = "com.paras.tailbridge"
    compileSdk = 36
    compileSdkExtension = 19
    buildToolsVersion = "37.0.0"
    defaultConfig {
        applicationId = identity["app"] as String
        minSdk = 26
        targetSdk = 34
        versionCode = identity[if (privateBuild) "qualification" else "stable"] as Int
        versionName = (identity["version"] as String) + if (privateBuild) "-qualification" else ""
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    buildTypes {
        debug {
            applicationIdSuffix = ".dev"
            versionNameSuffix = "-dev"
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
        }
        create("profile") {
            initWith(getByName("release"))
            applicationIdSuffix = ".dev"
            versionNameSuffix = "-profile"
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks += "release"
        }
    }
}

dependencies {
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.compose.material3:material3:1.3.2")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}

// Optional ARM64 Dev transport for testing against pre-multicall modules.
// Identify both side-by-side review variants in the launcher and chooser.
android.sourceSets.getByName("profile").manifest.srcFile("src/debug/AndroidManifest.xml")

// Only package the signed APK's extracted, read-only helper in Dev builds.
if (providers.gradleProperty("devSender").orNull != "false") {
    val libs = layout.buildDirectory.dir("generated/devSender")
    val sender = libs.get().file("arm64-v8a/librebornsend.so").asFile
    val buildSender = tasks.register<Exec>("buildDevSender") {
        workingDir("helper")
        environment(mapOf("GOOS" to "android", "GOARCH" to "arm64", "CGO_ENABLED" to "0"))
        commandLine("go", "build", "-mod=readonly", "-trimpath", "-buildvcs=false",
            "-ldflags=-s -w", "-o", sender.absolutePath, "./cmd/devsend")
    }
    android.sourceSets.getByName("debug").jniLibs.srcDir(libs)
    android.sourceSets.getByName("profile").jniLibs.srcDir(libs)
    android.packaging.jniLibs.useLegacyPackaging = true
    android.packaging.jniLibs.keepDebugSymbols.add("**/librebornsend.so")
    tasks.matching { it.name in setOf("mergeDebugJniLibFolders", "mergeProfileJniLibFolders") }.configureEach { dependsOn(buildSender) }
}

val guideAssets = layout.buildDirectory.dir("generated/guide")
val generateGuide by tasks.registering {
    val cli = file("../tailscale/scripts/reborn")
    val notices = listOf(file("../LICENSE"), file("../THIRD-PARTY-NOTICES.md"))
    inputs.files(cli, notices)
    outputs.dir(guideAssets)
    doLast {
        val dir = guideAssets.get().asFile.apply { mkdirs() }
        val help = cli.readText().substringAfter("cat <<'USAGE'\n", "").substringBefore("\nUSAGE", "")
        check(help.startsWith("reborn admin") && help.contains("reborn update policy"))
        dir.resolve("commands.txt").writeText(help)
        dir.resolve("notices.txt").writeText(notices.joinToString("\n\n") { it.readText() })
    }
}
android.sourceSets.getByName("main").assets.srcDir(guideAssets)
tasks.named("preBuild").configure { dependsOn(generateGuide) }
