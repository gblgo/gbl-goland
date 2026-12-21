import org.jetbrains.intellij.platform.gradle.TestFrameworkType

plugins {
    kotlin("jvm") version "2.4.0"
    id("org.jetbrains.intellij.platform") version "2.20.1"
}

group = "com.github.gblgo"
version = "0.1.0"

repositories {
    mavenCentral()
    intellijPlatform {
        intellijDependencies()
        defaultRepositories()
    }
}

dependencies {
    intellijPlatform {
        val localIde = providers.gradleProperty("golandHome").orElse(providers.environmentVariable("GOLAND_HOME"))
        if (localIde.isPresent) {
            local(localIde.get())
        } else {
            goland("2026.3.2")
        }
        bundledPlugin("org.jetbrains.plugins.go")
        bundledPlugin("com.intellij.platform.testRunner")
        testFramework(TestFrameworkType.Platform, "263.9005.82")
        javaCompiler("263.9005.82")
    }
    testImplementation(kotlin("test-junit"))
    testImplementation("junit:junit:4.13.2")
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_25)
    }
}

intellijPlatform {
    pluginConfiguration {
        name = "GBL"
        version = project.version.toString()
        ideaVersion {
            sinceBuild = "263"
            untilBuild = "263.*"
        }
    }
}

tasks.test {
    useJUnit()
    maxHeapSize = "1g"
    systemProperty("gbl.framework.path", providers.gradleProperty("gblFrameworkPath").getOrElse("${rootDir.parentFile}/gbl"))
    systemProperty("gbl.go.path", providers.gradleProperty("gblGoPath").getOrElse("go"))
}
