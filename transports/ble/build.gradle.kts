plugins {
    kotlin("jvm")
}

dependencies {
    implementation(project(":core:transfer"))
    implementation(project(":core:identity-domain"))
    implementation(project(":core:hybrid-transport-domain"))
    implementation(project(":core:hybrid-transport-contracts"))
    implementation(project(":core:secure-session-contracts"))
    implementation(libs.coroutines.core)

    testImplementation(libs.bundles.testing)
    testImplementation(project(":core:hybrid-transport-application"))
    testImplementation(project(":crypto:session-crypto-contracts"))
    testImplementation(project(":core:secure-session-application"))
    testImplementation(project(":core:secure-session-testing"))
    testImplementation(project(":core:secure-session-domain"))
    testImplementation(project(":core:identity-domain"))
    testImplementation(project(":core:identity-contracts"))
    testImplementation(project(":core:encounter-domain"))

    val androidHome = System.getenv("ANDROID_HOME") ?: System.getenv("ANDROID_SDK_ROOT") ?: "C:/Users/ruben/AppData/Local/Android/Sdk"
    val androidJar = file("$androidHome/platforms/android-34/android.jar")
    if (androidJar.exists()) {
        compileOnly(files(androidJar))
        testCompileOnly(files(androidJar))
        testRuntimeOnly(files(androidJar))
    }
}
