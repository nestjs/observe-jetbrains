import org.jetbrains.intellij.platform.gradle.TestFrameworkType
import org.jetbrains.kotlin.gradle.dsl.JvmDefaultMode

plugins {
    id("org.jetbrains.kotlin.jvm") version "2.2.20"
    id("org.jetbrains.intellij.platform")
}

group = "com.nestjs"
version = providers.gradleProperty("pluginVersion").get()

kotlin {
    jvmToolchain(21)
    compilerOptions {
        // Without copies of every method an IDE interface has a default for.
        jvmDefault = JvmDefaultMode.NO_COMPATIBILITY
    }
}

dependencies {
    intellijPlatform {
        // An installed copy instead of the one Gradle downloads: -PlocalIde=/path/WebStorm.app
        // Gradle picks the build for the Java it runs on, so an Intel Java gets an Intel IDE on Apple Silicon.
        val localIde = providers.gradleProperty("localIde").orNull
        if (localIde != null) local(localIde) else webstorm("2025.3.6.3")
        bundledPlugin("JavaScript")
        pluginVerifier()
        zipSigner()
        testFramework(TestFrameworkType.Platform)
    }
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.opentest4j:opentest4j:1.3.0")
}

intellijPlatform {
    pluginConfiguration {
        ideaVersion {
            sinceBuild = "253"
            // Open ended: the plugin is checked against newer versions, not held back from them.
            untilBuild = provider { null }
        }
    }
    pluginVerification {
        ides {
            // Other versions on this machine: -PverifyIdes=/path/WebStorm.app,/path/IntelliJ IDEA.app
            val others = providers.gradleProperty("verifyIdes").orNull?.split(",").orEmpty().filter { it.isNotBlank() }
            if (others.isEmpty()) current() else others.forEach { local(file(it.trim())) }
        }
    }
}
