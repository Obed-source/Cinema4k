plugins {
    `java`
    id("com.github.johnrengelman.shadow") version "8.1.1"
}

group = "io.github.obedsource.cinema4k"
version = "0.1.0-SNAPSHOT"

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(21))
    }
}

repositories {
    mavenCentral()
    maven("https://repo.papermc.io/repository/maven-public/")
    maven("https://repo.codemc.io/repository/maven-releases/")
}

dependencies {
    compileOnly("io.papermc.paper:paper-api:1.21.4-R0.1-SNAPSHOT")
    // Compile-only: the NMS map packets used by the fast playback path. Not shipped in the jar.
    compileOnly("io.papermc.paper:paper-server:1.21.4-R0.1-SNAPSHOT")
    implementation("org.xerial:sqlite-jdbc:3.46.1.3")
}

tasks {
    shadowJar {
        archiveClassifier.set("")
        relocate("org.sqlite", "io.github.obedsource.cinema4k.libs.sqlite")
    }
    build {
        dependsOn(shadowJar)
    }
    processResources {
        filteringCharset = "UTF-8"
        filesMatching("plugin.yml") {
            expand("version" to project.version)
        }
    }
}
