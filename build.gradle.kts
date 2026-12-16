plugins {
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.android) apply false
    alias(libs.plugins.android.application) apply false
}

subprojects {
    repositories {
        google()
        mavenCentral()
    }

    if (project.path != ":apps:android-spiker") {
        apply(plugin = "org.jetbrains.kotlin.jvm")

        configure<JavaPluginExtension> {
            sourceCompatibility = JavaVersion.VERSION_17
            targetCompatibility = JavaVersion.VERSION_17
        }

        configure<org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension> {
            jvmToolchain(17)
        }

        tasks.withType<Test> {
            useJUnitPlatform()
        }
    }
}

// The :storage parent project picks up legacy sources under storage/src/ that depend on
// excluded modules. Exclude its source directories so only child projects compile.
project(":storage") {
    the<JavaPluginExtension>().sourceSets {
        named("main") {
            java.setSrcDirs(emptyList<String>())
        }
    }
    tasks.named("compileKotlin") { enabled = false }
}
