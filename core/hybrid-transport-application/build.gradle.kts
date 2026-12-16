dependencies {
    implementation(project(":core:identity-domain"))
    implementation(project(":core:encounter-domain"))
    implementation(project(":core:secure-session-domain"))
    implementation(project(":core:secure-session-contracts"))
    implementation(project(":core:hybrid-transport-domain"))
    implementation(project(":core:hybrid-transport-contracts"))
    implementation(project(":crypto:session-crypto-contracts"))

    implementation(libs.coroutines.core)
    testImplementation(libs.bundles.testing)
}
