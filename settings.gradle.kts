pluginManagement {
    repositories {
        maven("https://maven.aliyun.com/repository/gradle-plugin")
        maven("https://maven.aliyun.com/repository/public")
        gradlePluginPortal()
    }
}

rootProject.name = "idea-ai-vcs-helper"
include("core-model", "settings-store", "ai-engine", "vcs-adapter", "plugin-app")
