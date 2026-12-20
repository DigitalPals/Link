pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        // Linphone SDK (AGPLv3, see docs/design/android-app/README.md section 4).
        // Only org.linphone artifacts may come from here.
        exclusiveContent {
            forRepository {
                maven { url = uri("https://download.linphone.org/maven_repository") }
            }
            filter { includeGroupByRegex("org\\.linphone.*") }
        }
    }
}

rootProject.name = "Link"
include(":app")
