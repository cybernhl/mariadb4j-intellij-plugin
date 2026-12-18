plugins {
    id("org.jetbrains.intellij.platform") version "2.18.1"
    java
    kotlin("jvm")
}

group = "ch.vorburger.mariadb4j"
version = "1.0-SNAPSHOT"

repositories {
    mavenCentral()
    intellijPlatform {
        defaultRepositories()
    }
}

dependencies {
    // Shared headless core (batch 4): instance engine, binary download,
    // MariaDB4j runtime. spring-core/exec come transitively via core's api.
    implementation(project(":mariadb4j-core"))

    intellijPlatform {
        intellijIdeaCommunity("2024.1")
        bundledPlugin("com.intellij.java")
    }
}

intellijPlatform {
    pluginConfiguration {
        name.set("MariaDB4j Manager")
        ideaVersion {
            sinceBuild.set("222")
//            untilBuild.set("263.*")
        }
    }
}

tasks {
    withType<org.jetbrains.kotlin.gradle.tasks.KotlinJvmCompile> {
        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        }
    }
}
