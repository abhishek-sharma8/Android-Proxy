plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "com.example.corsproxyhost"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.example.corsproxyhost"
        minSdk = 24
        targetSdk = 34
        versionCode = 1
        versionName = "1.0"

        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
    }

    packaging {
        jniLibs {
            // The Go proxy is shipped as libcorsproxy.so and executed from nativeLibraryDir,
            // so it must be extracted to disk at install time.
            useLegacyPackaging = true
            // It is an executable, not a shared library: never strip it.
            keepDebugSymbols += "**/libcorsproxy.so"
        }
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.material3)
    implementation(libs.kotlinx.coroutines.android)
}

// Fail fast with a clear message if CI did not build the Go binary first.
val checkProxyBinary by tasks.registering {
    val binary = layout.projectDirectory.file("src/main/jniLibs/arm64-v8a/libcorsproxy.so")
    doLast {
        check(binary.asFile.exists()) {
            "Missing ${binary.asFile}. Build the Go proxy first (see .github/workflows/build.yml)."
        }
    }
}

tasks.matching { it.name == "preBuild" }.configureEach {
    dependsOn(checkProxyBinary)
}
