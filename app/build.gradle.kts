import java.io.FileInputStream
import java.util.Properties
import org.gradle.testing.jacoco.plugins.JacocoTaskExtension
import org.gradle.testing.jacoco.tasks.JacocoReport

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    jacoco
}

// Release signing inputs, read from env vars (CI) or a local, git-ignored
// keystore.properties (local release builds). Nothing secret is committed.
// See RELEASING.md.
val keystoreProps = Properties().apply {
    val f = rootProject.file("keystore.properties")
    if (f.exists()) FileInputStream(f).use { load(it) }
}
fun releaseSecret(env: String, prop: String): String? =
    System.getenv(env) ?: keystoreProps.getProperty(prop)

android {
    namespace = "com.portalhacks.frame"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.portalhacks.frame"
        minSdk = 23
        targetSdk = 29
        versionCode = 110
        versionName = "1.8.8"

    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        isCoreLibraryDesugaringEnabled = true
    }

    buildFeatures {
        compose = true
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    // Build the existing in-place layout (no file moves during the migration).
    sourceSets["main"].apply {
        manifest.srcFile("AndroidManifest.xml")
        java.setSrcDirs(listOf("src"))
        kotlin.setSrcDirs(listOf("src"))
        res.setSrcDirs(listOf("res"))
        assets.setSrcDirs(listOf("assets"))
    }
    sourceSets["test"].apply {
        java.setSrcDirs(listOf("test"))
        kotlin.setSrcDirs(listOf("test"))
    }

    signingConfigs {
        create("release") {
            val ksPath = releaseSecret("FRAME_KEYSTORE", "storeFile")
            if (ksPath != null && file(ksPath).exists()) {
                storeFile = file(ksPath)
                storePassword = releaseSecret("FRAME_KEYSTORE_PASSWORD", "storePassword")
                keyAlias = releaseSecret("FRAME_KEY_ALIAS", "keyAlias")
                keyPassword = releaseSecret("FRAME_KEY_PASSWORD", "keyPassword")
                enableV1Signing = true
                enableV2Signing = true
            }
        }
    }

    buildTypes {
        getByName("release") {
            // R8: shrink + obfuscate the code and strip unused resources for the release APK.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            // Sign the release only when a keystore is configured; otherwise
            // assembleRelease still builds, producing an unsigned APK.
            if (signingConfigs.getByName("release").storeFile != null) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    lint {
        // The app deliberately targets API 29 for the Meta Portal Go and is
        // sideloaded (not shipped via Google Play), so Play's "target a recent API
        // level" requirement doesn't apply. Don't fail the release build on it.
        disable += "ExpiredTargetSdkVersion"
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

jacoco {
    toolVersion = "0.8.13"
}

tasks.withType<Test>().configureEach {
    configure<JacocoTaskExtension> {
        // Required for Robolectric-instrumented classes under JaCoCo.
        isIncludeNoLocationClasses = true
        excludes = listOf("jdk.internal.*")
    }
}

val jacocoExcludes = listOf(
    // Android generated classes
    "**/R.class",
    "**/R$*.class",
    "**/BuildConfig.*",
    "**/Manifest*.*",
    "**/*Test*.*",
    "android/**/*.*",
    // Bindings / generated adapters
    "**/databinding/**",
    "**/android/databinding/**",
    "**/BR.class",
    "**/*_Factory.*",
    "**/*_MembersInjector.*",
    "**/*JsonAdapter.*",
    // Compose compiler generated boilerplate
    "**/ComposableSingletons$*.*",
    "**/*\$inlined\$*.*",
    // Pure UI / visual View & Compose boilerplate (core logic stays included)
    "**/ThemeKt*.*",
    "**/Ui.class",
    "**/Ui$*.class",
    "**/SettingsActivity*.*",
    "**/PhotosActivity*.*",
    "**/FullscreenQrScreen*.*",
    "**/UpdateAvailableDialog*.*",
    "**/CoverFlowArtView*.*",
    "**/RotaryVolumeDialView*.*",
    "**/EspSplitClockView*.*",
    "**/NativeClockHostView*.*",
)

tasks.register<JacocoReport>("jacocoTestReport") {
    dependsOn("testDebugUnitTest")
    group = "verification"
    description = "Generates JaCoCo XML and HTML unit-test coverage reports for debug."

    reports {
        xml.required.set(true)
        xml.outputLocation.set(layout.buildDirectory.file("reports/jacoco/jacocoTestReport.xml"))
        html.required.set(true)
        html.outputLocation.set(layout.buildDirectory.dir("reports/jacoco/html"))
        csv.required.set(false)
    }

    val kotlinDebugClasses = fileTree(layout.buildDirectory.dir("tmp/kotlin-classes/debug")) {
        exclude(jacocoExcludes)
    }
    val javaDebugClasses = fileTree(
        layout.buildDirectory.dir("intermediates/javac/debug/compileDebugJavaWithJavac/classes")
    ) {
        exclude(jacocoExcludes)
    }

    classDirectories.setFrom(kotlinDebugClasses, javaDebugClasses)
    sourceDirectories.setFrom(files("src"))
    executionData.setFrom(
        fileTree(layout.buildDirectory) {
            include(
                "jacoco/testDebugUnitTest.exec",
                "outputs/unit_test_code_coverage/debugUnitTest/testDebugUnitTest.exec",
            )
        }
    )
}

dependencies {
    implementation(project(":airplay"))
    implementation(libs.zxing.core)
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("com.google.mlkit:face-detection:16.1.7")

    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.graphics)
    implementation(libs.compose.foundation)
    implementation(libs.compose.material3)
    implementation(libs.compose.material.icons.core)
    implementation(libs.androidx.activity.compose)
    implementation("com.github.Sendspin:sendspin-jvm:v0.3.4")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.squareup.moshi:moshi:1.15.1")
    implementation("com.squareup.moshi:moshi-kotlin:1.15.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("androidx.work:work-runtime-ktx:2.9.1")
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.0.4")
    testImplementation("junit:junit:4.13.2")
    testImplementation(libs.robolectric)
    testImplementation("androidx.work:work-testing:2.9.1")
}
