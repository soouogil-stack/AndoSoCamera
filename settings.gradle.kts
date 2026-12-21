pluginManagement {
    repositories {
        google()
        // espelho do Maven Central no Google: quando o repo.maven.apache.org recusa por excesso de pedidos (429)
        maven("https://maven-central.storage-download.googleapis.com/maven2/")
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        // espelho do Maven Central no Google: quando o repo.maven.apache.org recusa por excesso de pedidos (429)
        maven("https://maven-central.storage-download.googleapis.com/maven2/")
        mavenCentral()
    }
}
rootProject.name = "AndoSoCamera"
include(":app")
