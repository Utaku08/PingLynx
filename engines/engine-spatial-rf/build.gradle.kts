import org.gradle.jvm.tasks.Jar
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    `java-library`
    alias(libs.plugins.kotlin.jvm)
}

java {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_11)
    }
}

dependencies {
    api(project(":core:core-model"))
    api(project(":engines:engine-bus"))
    api(libs.kotlinx.coroutines.core)
    testImplementation(libs.junit)
}

tasks.named<Jar>("jar") {
    from(layout.projectDirectory.file("consumer-rules.pro")) {
        into("META-INF/proguard")
        rename { "engine-spatial-rf.pro" }
    }
}
