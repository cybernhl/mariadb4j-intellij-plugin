plugins {
    application
    kotlin("jvm")
}

group = "ch.vorburger.mariadb4j"
version = "1.0-SNAPSHOT"

java {
    // Consumers compile with jvmTarget 17; without this the published
    // variant advertises the build JDK (21) and Gradle cannot resolve
    // project :mariadb4j-core from the plugin/CLI compile classpaths.
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

repositories {
    mavenCentral()
}

dependencies {
    implementation(project(":mariadb4j-core"))
}

application {
    mainClass.set("ch.vorburger.mariadb4j.cli.MainKt")
    applicationName = "mariadb4j-cli"
}

tasks {
    withType<org.jetbrains.kotlin.gradle.tasks.KotlinJvmCompile> {
        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        }
    }
}
