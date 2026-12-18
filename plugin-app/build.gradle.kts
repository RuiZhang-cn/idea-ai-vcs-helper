plugins {
    kotlin("jvm")
}

dependencies {
    implementation(project(":core-model"))
    implementation(project(":settings-store"))
    implementation(project(":ai-engine"))
    implementation(project(":vcs-adapter"))
}
