plugins {
    `java-library`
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
    // api: consumers (plugin zip, CLI distribution) need these at runtime,
    // and core's public surface exposes exec types (ManagedProcess).
    api("org.springframework:spring-core:6.2.3")
    api("ch.vorburger.exec:exec:3.3.2")
    // javax.annotation.PostConstruct/PreDestroy used by MariaDB4jService;
    // previously supplied implicitly by the IntelliJ platform classpath.
    implementation("jakarta.annotation:jakarta.annotation-api:2.1.1")
}

tasks {
    withType<org.jetbrains.kotlin.gradle.tasks.KotlinJvmCompile> {
        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        }
    }
}
