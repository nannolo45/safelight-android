// The computer app: a build of its own, so the phone app's build doesn't need Compose.
pluginManagement { repositories { gradlePluginPortal(); mavenCentral(); google() } }
dependencyResolutionManagement { repositories { google(); mavenCentral() } }
rootProject.name = "Safelight"
