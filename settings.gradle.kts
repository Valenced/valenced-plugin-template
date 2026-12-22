import java.io.File

pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        // Xposed API (provided by the framework at runtime).
        maven(url = "https://api.xposed.info/")
        // The Valenced plugin API is published to GitHub Packages.
        maven {
            url = uri("https://maven.pkg.github.com/Valenced/valenced")
            credentials(PasswordCredentials::class) {
                username = providers.gradleProperty("GitHubPackagesUsername").orNull
                    ?: System.getenv("GITHUB_ACTOR")
                password = providers.gradleProperty("GitHubPackagesPassword").orNull
                    ?: System.getenv("GITHUB_TOKEN")
            }
        }
    }
}

rootProject.name = "valenced-plugin-template"

val pluginRoots = listOf("plugins", "themes")

// Each `plugins/<name>/` or `themes/<name>/` folder with native sources (`src/main` for Android, `src/ios` for iOS) is a native plugin module (`:plugins:<name>` or `:themes:<name>`).
// Plugins with neither are JS-only and are packaged without a Gradle project.
pluginRoots.forEach { root ->
    file(root).listFiles()
        ?.filter {
            it.isDirectory &&
                (File(it, "src/main").isDirectory || File(it, "src/ios").isDirectory)
        }
        ?.sortedBy { it.name }
        ?.forEach { dir -> include(":$root:${dir.name}") }
}
