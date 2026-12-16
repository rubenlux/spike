dependencies {
    implementation(project(":core:identity-domain"))
    implementation(project(":core:encounter-domain"))
    implementation(project(":core:secure-session-domain"))

    implementation(libs.coroutines.core)
    testImplementation(libs.bundles.testing)
}
