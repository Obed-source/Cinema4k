plugins {
    `java`
    id("com.gradleup.shadow") version "9.6.1"
    // Compile against Paper's Mojang-mapped server classes (NMS packets for maps and the glyph screen).
    // Nothing from it is shipped in the jar.
    id("io.papermc.paperweight.userdev") version "2.0.0-beta.24"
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
    // Paper API + server internals, compile-only. Paper 1.20.5+ runs with Mojang names, so the jar
    // is not reobfuscated (see reobfArtifactConfiguration below).
    paperweight.paperDevBundle("1.21.4-R0.1-SNAPSHOT")
    implementation("org.xerial:sqlite-jdbc:3.46.1.3")
}

paperweight.reobfArtifactConfiguration = io.papermc.paperweight.userdev.ReobfArtifactConfiguration.MOJANG_PRODUCTION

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
