plugins {
    application
    kotlin("jvm")
}

group = "ch.vorburger.mariadb4j"
version = "1.0-SNAPSHOT"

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
