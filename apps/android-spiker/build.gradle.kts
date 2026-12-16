plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "spike.android"
    compileSdk = 34

    defaultConfig {
        applicationId = "spike.android"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "1.0.0"
    }

    signingConfigs {
        getByName("debug") {
            enableV1Signing = true
            enableV2Signing = true
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        debug {
            applicationIdSuffix = ".debug"
            isDebuggable = true
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
            excludes += "/META-INF/versions/9/OSGI-INF/MANIFEST.MF"
        }
    }

    testOptions {
        unitTests.all {
            it.useJUnitPlatform()
        }
    }
}

dependencies {
    implementation(libs.kotlin.stdlib)
    implementation(libs.coroutines.core)
    implementation(libs.coroutines.android)

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.material)
    implementation(libs.androidx.activity.ktx)
    implementation(libs.bouncycastle.bcprov)

    // Spiker Core & Transport Modules
    implementation(project(":core:hybrid-transport-application"))
    implementation(project(":core:hybrid-transport-contracts"))
    implementation(project(":core:hybrid-transport-domain"))
    implementation(project(":transports:ble"))
    implementation(project(":transports:wifi-direct"))
    implementation(project(":core:secure-session-application"))
    implementation(project(":core:secure-session-contracts"))
    implementation(project(":core:secure-session-domain"))
    implementation(project(":crypto:session-crypto-contracts"))
    implementation(project(":core:identity-domain"))
    implementation(project(":core:identity-contracts"))
    implementation(project(":core:encounter-domain"))
    implementation(project(":core:peer-directory-domain"))
    implementation(project(":core:peer-directory-contracts"))
    implementation(project(":core:peer-directory-application"))
    implementation(project(":storage:peer-directory-storage-contracts"))
    implementation(project(":core:security-domain"))
    implementation(project(":core:security-contracts"))
    implementation(project(":core:security-application"))
    implementation(project(":storage:security-storage-contracts"))

    testImplementation(libs.junit.jupiter.api)
    testRuntimeOnly(libs.junit.jupiter.engine)
    testImplementation(libs.coroutines.test)
    testImplementation(project(":core:secure-session-testing"))
    testImplementation(project(":core:peer-directory-testing"))
    testImplementation(project(":core:security-testing"))
}

