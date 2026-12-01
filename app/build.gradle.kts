plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "io.github.muntashirakon.bcl"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "io.github.muntashirakon.bcl"
        minSdk = 21
        targetSdk = 37
        versionCode = 27
        versionName = "1.1.0"
    }

    signingConfigs {
        getByName("debug") {
            storeFile = file("dev_keystore.jks")
            storePassword = "kJCp!Bda#PBdN2RLK%yMK@hatq&69E"
            keyPassword = "kJCp!Bda#PBdN2RLK%yMK@hatq&69E"
            keyAlias = "key0"
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-DEBUG"
            resValue("string", "app_name", "BCL Debug")
            resValue("string", "app_short_name", "BCL Debug")
        }
        release {
            optimization {
                enable = true
            }
            resValue("string", "app_name", "Battery Charge Limiter")
            resValue("string", "app_short_name", "BCL")
        }
        create("fdroid") {
            optimization {
                enable = true
            }
            applicationIdSuffix = ".fdroid"
            resValue("string", "app_name", "Battery Charge Limiter")
            resValue("string", "app_short_name", "BCL")
        }
    }

    buildFeatures {
        buildConfig = true
        resValues = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }

    lint {
        abortOnError = false
    }
}

dependencies {
    implementation(libs.material)
    implementation(libs.core.splashscreen)
    implementation(libs.preference)
    implementation(libs.core)
    implementation(libs.gson)
}