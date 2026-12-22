import org.jetbrains.intellij.platform.gradle.TestFrameworkType
import org.jetbrains.intellij.platform.gradle.IntelliJPlatformType

plugins {
    kotlin("jvm") version "2.3.20"
    id("org.jetbrains.intellij.platform") version "2.20.1"
}

group = "com.github.gblgo"
version = "0.1.1"

repositories {
    mavenCentral()
    intellijPlatform {
        intellijDependencies()
        defaultRepositories()
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    intellijPlatform {
        val localSdk = providers.gradleProperty("golandHome")
        if (localSdk.isPresent) local(localSdk.get()) else goland("2024.1")
        bundledPlugin("org.jetbrains.plugins.go")
        testFramework(TestFrameworkType.Platform)
        javaCompiler("241.14494.238")
    }
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    jvmToolchain(21)
    compilerOptions {
        jvmDefault.set(org.jetbrains.kotlin.gradle.dsl.JvmDefaultMode.NO_COMPATIBILITY)
        languageVersion.set(org.jetbrains.kotlin.gradle.dsl.KotlinVersion.KOTLIN_1_9)
        apiVersion.set(org.jetbrains.kotlin.gradle.dsl.KotlinVersion.KOTLIN_1_9)
    }
}

// GoLand 2024.1 runs on Java 17 even when Gradle uses JDK 21.
tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinJvmCompile>().configureEach {
    compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
}

intellijPlatform {
    pluginConfiguration.name.set("GBL Framework")
    pluginConfiguration.version.set(project.version.toString())
    pluginConfiguration.ideaVersion.sinceBuild.set("241")
    pluginConfiguration.ideaVersion.untilBuild.set("263.*")
    pluginVerification {
        ides {
            listOf("2024.1", "2024.2", "2025.2", "2026.3.1").forEach { version ->
                create(IntelliJPlatformType.GoLand, version)
            }
        }
    }
    publishing.token.set(providers.environmentVariable("JETBRAINS_MARKETPLACE_TOKEN"))
}
