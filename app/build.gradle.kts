import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
}

android {
    namespace = "com.stayconnect.app"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.stayconnect.app"
        minSdk = 29
        targetSdk = 36
        versionCode = providers.gradleProperty("releaseVersionCode").orNull?.toIntOrNull() ?: 54
        versionName = providers.gradleProperty("releaseVersionName").orNull ?: "7.7"
    }

    val keystoreProps = Properties().apply {
        val env = System.getenv()
        if (
            env["ANDROID_KEYSTORE_FILE"].orEmpty().isNotBlank() &&
            env["ANDROID_KEYSTORE_PASSWORD"].orEmpty().isNotBlank() &&
            env["ANDROID_KEY_ALIAS"].orEmpty().isNotBlank() &&
            env["ANDROID_KEY_PASSWORD"].orEmpty().isNotBlank()
        ) {
            setProperty("storeFile", env.getValue("ANDROID_KEYSTORE_FILE"))
            setProperty("storePassword", env.getValue("ANDROID_KEYSTORE_PASSWORD"))
            setProperty("keyAlias", env.getValue("ANDROID_KEY_ALIAS"))
            setProperty("keyPassword", env.getValue("ANDROID_KEY_PASSWORD"))
        } else {
            rootProject.file("keystore.properties").takeIf { it.exists() }?.inputStream()?.use { load(it) }
        }
    }
    signingConfigs {
        if (keystoreProps.isNotEmpty()) {
            create("release") {
                storeFile = rootProject.file(keystoreProps.getProperty("storeFile"))
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release")
        }
    }

    packaging {
        // Библиотека sccore/Yggdrasil-lite загружается через JNI без отдельного tcp_node процесса.
        jniLibs.useLegacyPackaging = true
        resources.merges += setOf("META-INF/**/LICENSE*", "META-INF/**/NOTICE*")
        resources.excludes += setOf(
            "META-INF/*.version",
            "kotlin/**",
            "DebugProbesKt.bin",
        )
    }

    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        compose = true
    }
    testOptions {
        // android.util.Log в юнит-тестах не падает, а возвращает значение по умолчанию.
        unitTests.isReturnDefaultValues = true
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

val generatedLicenseAssets = layout.buildDirectory.dir("generated/licenseAssets")
android.sourceSets.getByName("main").assets.srcDir(generatedLicenseAssets)
val copyProjectLicenses by tasks.registering(Copy::class) {
    from(rootProject.file("LICENSE")) { rename { "MPL-2.0.txt" } }
    from(rootProject.file("NOTICE")) { rename { "THIRD_PARTY_NOTICES.txt" } }
    into(generatedLicenseAssets.map { it.dir("licenses") })
}
tasks.named("preBuild").configure { dependsOn(copyProjectLicenses) }

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.navigation.compose)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.ui)
    implementation(libs.androidx.ui.tooling.preview)
    implementation(libs.androidx.material3)
    implementation(libs.androidx.material.icons.extended)
    debugImplementation(libs.androidx.ui.tooling)

    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)

    implementation(libs.zxing.core)
    implementation(libs.zxing.embedded)

    implementation(libs.tink)
    implementation(libs.okhttp)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.androidx.work)
    implementation(libs.androidx.exifinterface)
    implementation(libs.osmdroid)
    implementation(libs.mlkit.text)

    testImplementation(libs.junit)
}
