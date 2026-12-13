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
        // The Xposed API (compileOnly) for the LSPosed module, xposed/NfcCoexistModule.
        maven("https://api.xposed.info/") { content { includeGroup("de.robv.android.xposed") } }
    }
}

rootProject.name = "namedrop-card"

include(":app")
// the NameDrop animation library (ui/), shown by the home screen.
include(":ui")
