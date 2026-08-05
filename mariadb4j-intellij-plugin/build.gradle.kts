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
//    implementation(project(":mariaDB4j-core"))
    implementation("ch.vorburger.mariaDB4j:mariaDB4j-core:3.3.1")
    // MariaDB4j-core dependencies that are marked as compileOnly there
    implementation("org.springframework:spring-core:6.2.3")
    
    // External dependencies required by core
    implementation("ch.vorburger.exec:exec:3.3.2")
    implementation("org.apache.commons:commons-lang3:3.20.0")
    implementation("commons-io:commons-io:2.22.0")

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
