plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "baby.bot.app"

    compileSdk = 37


    defaultConfig {
        applicationId = "baby.bot.app"
        minSdk = 24
        //noinspection OldTargetApi
        targetSdk = 36
        versionCode = 31
        versionName = "1.0.31"


        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    // 16 KB page size compatibility. Google Play will reject apps that
    // don't support 16 KB page sizes after May 31, 2026 (extended from
    // the original Nov 1, 2025 deadline). AGP 9.1.1 (our version)
    // handles app-level ELF alignment automatically. Setting
    // useLegacyPackaging = false ensures native libs are packed as
    // uncompressed and page-aligned in the APK rather than the legacy
    // ZIP-compressed mode that interferes with alignment.
    //
    // What this DOES fix: any app-bundled .so files and the MediaPipe
    // libmediapipe_tasks_vision_jni.so once we're on >=0.10.26.1
    // (currently 0.10.29 - 16KB-aligned per Google's release notes).
    //
    // What this does NOT fix: ML Kit native libs
    // (libmlkit_google_ocr_pipeline.so, libmlkitcommonpipeline.so) -
    // those need Google to ship 16KB-aligned versions of
    // com.google.mlkit:text-recognition, image-labeling, and
    // object-detection. We are already on the latest available
    // versions of all three. Watch
    // https://github.com/googlesamples/mlkit/issues/975 for updates.
    //
    // The debuggable-app dialog only shows on debug builds. Release
    // builds shipped to testers via internal track / Play Store
    // don't surface this warning to end users.
    packaging {
        jniLibs {
            useLegacyPackaging = false
        }
    }
    packaging {
        resources {
            excludes += setOf(
                "META-INF/NOTICE.md",
                "META-INF/LICENSE.md",
                "META-INF/DEPENDENCIES",
                "META-INF/NOTICE",
                "META-INF/LICENSE",
                "META-INF/LICENSE.txt",
                "META-INF/NOTICE.txt",
                "META-INF/INDEX.LIST",
            )
        }
    }
}




dependencies {
    // Core - from catalog
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.activity.compose)

    // Fragment - required by lint when using registerForActivityResult in
    // a ComponentActivity. Older transitive fragment versions break
    // permission callbacks; lint blocks release builds without 1.3.0+.
    implementation(libs.androidx.fragment.ktx)

    // Compose BOM - from catalog
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)

    // Lifecycle - from catalog
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)

    // Navigation - from catalog
    implementation(libs.androidx.navigation.compose)

    // Coroutines - from catalog
    implementation(libs.kotlinx.coroutines.android)

    // Networking (direct - not in catalog)
    implementation(libs.okhttp)
    implementation(libs.okhttp.sse)

    // JSON (direct - not in catalog)
    implementation(libs.gson)



    // DataStore (direct - not in catalog)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.androidx.ui.graphics)

    // Testing - from catalog
    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    debugImplementation(libs.androidx.compose.ui.tooling)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
    implementation(libs.play.services.ads)
    implementation(libs.play.services.location)

    // Image online search
    implementation(libs.text.recognition)
    implementation(libs.image.labeling)
    // Literal-string syntax for these two: the typesafe accessor for
    // `object-detection` becomes `libs.object.detection`, and `object`
    // is a Kotlin keyword - the parser chokes on it ("Expecting a class
    // body"). Same defensive choice for mediapipe to keep both lines
    // consistent. Versions still tracked in libs.versions.toml so a
    // bump-the-version PR only changes one place.
    implementation("com.google.mlkit:object-detection:17.0.2")
    implementation("com.google.mediapipe:tasks-vision:1.2.2")
    implementation("androidx.exifinterface:exifinterface:1.4.2")

    // Android media player for video generating
    implementation("androidx.media3:media3-exoplayer:1.4.1")
    implementation("androidx.media3:media3-ui:1.4.1")

    // Email sending via SMTP (Jakarta Mail, formerly JavaMail).
    // Android-compatible build from Sun/Oracle. ~700KB to APK.
    implementation("com.sun.mail:android-mail:1.6.8")
    implementation("com.sun.mail:android-activation:1.6.8")
    implementation(libs.jakarta.mail)
    implementation(libs.jakarta.activation)

    // PDF text extraction. Apache 2.0 licence, ~5MB binary.
    implementation(libs.pdfbox.android)
}