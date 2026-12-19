rootProject.name = "peerbanhelper"

pluginManagement {
    repositories {
        maven {
            url = uri("https://maven-central.storage-download.googleapis.com/maven2/")
        }
        maven {
            name = "ej-technologies"
            url = uri("https://maven.ej-technologies.com/repository")
        }
        maven {
            name = "spring-snapshots"
            url = uri("https://repo.spring.io/snapshot")
        }
        gradlePluginPortal()
        mavenCentral()
    }
    plugins {
        kotlin("jvm") version "2.5.0"
    }
}
plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

include(":rule-plugin-demo")
project(":rule-plugin-demo").projectDir = file("examples/rule-plugin")
