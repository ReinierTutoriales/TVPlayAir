plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "com.tvplayair.receiver"
    compileSdk {
        version = release(37) {
            minorApiLevel = 2
        }
    }
    ndkVersion = "30.0.16248370"

    defaultConfig {
        applicationId = "com.tvplayair.receiver"
        minSdk = 24
        targetSdk = 35
        versionCode = providers.gradleProperty("tvplayairVersionCode").getOrElse("1").toInt()
        versionName = providers.gradleProperty("tvplayairVersionName").getOrElse("0.1.0")

        externalNativeBuild {
            cmake {
                arguments += listOf("-DANDROID_STL=c++_shared", "-DANDROID_WEAK_API_DEFS=ON")
            }
        }
    }

    buildTypes {
        debug {
            // CI hands this APK to real TVs. Debuggable code and -O0 audio callbacks stutter there.
            // Pass -PtvplayairDebuggable to attach a debugger.
            val debuggable = providers.gradleProperty("tvplayairDebuggable").isPresent
            isDebuggable = debuggable
            // R8 makes Compose and ExoPlayer faster and leaves out the code that nobody calls.
            isMinifyEnabled = !debuggable
            isShrinkResources = !debuggable
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            externalNativeBuild {
                cmake {
                    arguments += "-DCMAKE_BUILD_TYPE=RelWithDebInfo"
                }
            }
        }
        // The signed APK gets the same optimization as the test APK.
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    buildFeatures {
        compose = true
        aidl = true
        prefab = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "4.4.5"
        }
    }
}

dependencies {
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.animation)
    // Only for the progress indicators that TV Material does not have.
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.tv.material)
    implementation(libs.oboe)
    implementation(libs.androidx.media3.session)
    implementation(libs.androidx.media3.container)
    implementation(libs.androidx.media3.exoplayer)
    implementation(libs.androidx.media3.exoplayer.hls)
    implementation(libs.androidx.media3.exoplayer.dash)
    implementation(libs.bouncycastle.bcprov)

    testImplementation(libs.junit)
}
