import org.gradle.api.plugins.JavaPluginExtension
import org.gradle.api.tasks.Sync
import org.gradle.api.tasks.bundling.Zip
import org.gradle.api.tasks.compile.JavaCompile
import org.gradle.api.tasks.testing.Test
import org.gradle.api.tasks.testing.logging.TestExceptionFormat
import org.gradle.api.tasks.testing.logging.TestLogEvent
import org.gradle.jvm.tasks.Jar
import org.gradle.jvm.toolchain.JavaLanguageVersion
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

plugins {
    base
    kotlin("jvm") version "2.4.10" apply false
}

allprojects {
    group = "dev.local.aivcshelper"
    version = "1.0.0"

    repositories {
        maven("https://maven.aliyun.com/repository/public")
        mavenCentral()
    }
}

val ideaHome = providers.gradleProperty("ideaHome")
    .orElse("C:/Program Files/JetBrains/IntelliJ IDEA 2025.3.2")
    .get()
val ideaUserPlugins = providers.gradleProperty("ideaUserPlugins")
    .orElse("${System.getProperty("user.home").replace("\\", "/")}/AppData/Roaming/JetBrains/IntelliJIdea2026.3/plugins")
    .get()
val ideaJbrJava = file("$ideaHome/jbr/bin/java.exe")

val ideaJarDirs = listOf(
    "$ideaHome/lib",
    "$ideaHome/modules",
    "$ideaHome/plugins/platform-vcs-plugin/lib",
    "$ideaHome/plugins/platform-vcs-plugin/lib/modules",
    "$ideaHome/plugins/vcs-git/lib",
    "$ideaHome/plugins/vcs-git/lib/modules",
    "$ideaUserPlugins/vcs-svn/lib"
)

val ideaCompileLibs = files(
    ideaJarDirs.map { dir ->
        fileTree(dir) {
            include("*.jar")
        }
    }
)

subprojects {
    plugins.withId("org.jetbrains.kotlin.jvm") {
        extensions.configure<JavaPluginExtension> {
            toolchain {
                languageVersion.set(JavaLanguageVersion.of(21))
            }
        }

        extensions.configure<KotlinJvmProjectExtension> {
            jvmToolchain(21)
        }

        tasks.withType<KotlinCompile>().configureEach {
            compilerOptions {
                jvmTarget.set(JvmTarget.JVM_21)
                freeCompilerArgs.add("-Xjsr305=strict")
            }
        }

        tasks.withType<JavaCompile>().configureEach {
            options.encoding = "UTF-8"
        }

        dependencies {
            "compileOnly"("org.jetbrains.kotlin:kotlin-stdlib:2.4.10")
            "testImplementation"("org.jetbrains.kotlin:kotlin-stdlib:2.4.10")
            "compileOnly"(ideaCompileLibs)
            "testCompileOnly"(ideaCompileLibs)
            "testRuntimeOnly"(ideaCompileLibs)
            "testImplementation"(platform("org.junit:junit-bom:5.12.2"))
            "testImplementation"("org.junit.jupiter:junit-jupiter")
            "testRuntimeOnly"("org.junit.platform:junit-platform-launcher")
        }

        tasks.withType<Test>().configureEach {
            useJUnitPlatform()
            if (ideaJbrJava.isFile) {
                executable = ideaJbrJava.absolutePath
            }
            testLogging {
                events(TestLogEvent.PASSED, TestLogEvent.SKIPPED, TestLogEvent.FAILED)
                exceptionFormat = TestExceptionFormat.FULL
            }
        }
    }
}

val pluginModules = listOf("core-model", "settings-store", "ai-engine", "vcs-adapter", "plugin-app")

val assemblePluginDir by tasks.registering(Sync::class) {
    group = "distribution"
    description = "Assemble plugin lib directory containing only the 5 self-developed module JARs."
    into(layout.buildDirectory.dir("plugin-dist/idea-ai-vcs-helper/lib"))
    pluginModules.forEach { moduleName ->
        val subproject = project(":$moduleName")
        subproject.plugins.withId("java") {
            val jarTask = subproject.tasks.named<Jar>("jar")
            dependsOn(jarTask)
            from(jarTask.map { it.archiveFile })
        }
    }
}

val buildPluginZip by tasks.registering(Zip::class) {
    group = "distribution"
    description = "Build the IDEA plugin distribution ZIP archive."
    dependsOn(assemblePluginDir)
    archiveBaseName.set("idea-ai-vcs-helper")
    archiveVersion.set(project.version.toString())
    destinationDirectory.set(layout.buildDirectory.dir("distributions"))
    from(assemblePluginDir) {
        into("idea-ai-vcs-helper/lib")
    }
}
