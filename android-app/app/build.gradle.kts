plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "com.nightowls.navsight"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "com.nightowls.navsight"
        minSdk = 26
        targetSdk = 37
        versionCode = 1
        versionName = "1.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        //smaller APK and faster build
        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    buildTypes {
        release {
            optimization {
                enable = true
                packageScope = setOf("androidx.**", "kotlin.**", "kotlinx.**")
            }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    // day2
    androidResources {
        noCompress += "tflite"
        noCompress += "onnx"        // NEW: keeps the model loadable
    }
}

dependencies {
    implementation(libs.androidx.activity.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.constraintlayout)
    implementation(libs.androidx.core.ktx)
    implementation(libs.material)
    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
    val cameraxVersion = "1.6.2"
    implementation("androidx.camera:camera-core:$cameraxVersion")
    implementation("androidx.camera:camera-camera2:$cameraxVersion")
    implementation("androidx.camera:camera-lifecycle:$cameraxVersion")
    implementation("androidx.camera:camera-view:$cameraxVersion")
    // day2
    implementation("com.google.ai.edge.litert:litert:2.1.5")
    implementation(files("libs/sherpa-onnx-1.13.7.aar"))
    //read assistent
    implementation("cz.adaptech.tesseract4android:tesseract4android-openmp:4.9.0")
    implementation("com.google.mlkit:language-id:17.0.6")   // checks the language of the OCR text
    implementation("com.google.mlkit:text-recognition:16.0.1")   // reads English handwriting on the phone
}