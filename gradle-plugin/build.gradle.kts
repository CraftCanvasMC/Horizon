import com.diffplug.gradle.spotless.SpotlessExtension
import org.gradle.api.tasks.testing.logging.TestExceptionFormat
import org.gradle.api.tasks.testing.logging.TestLogEvent
import org.gradle.plugin.compatibility.compatibility
import org.jetbrains.kotlin.gradle.dsl.JvmDefaultMode
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    `kotlin-dsl`
    alias(libs.plugins.blossom)
    alias(libs.plugins.plugin.publish)
    alias(libs.plugins.spotless)
    alias(libs.plugins.shadow)
}

val javaVersion = 21

val userdev = configurations.dependencyScope("userdev")
val userdevResolvable = configurations.resolvable("userdevResolvable")

configurations {
    compileOnly {
        extendsFrom(userdev)
    }
    testImplementation {
        extendsFrom(userdev)
    }
}

repositories {
    gradlePluginPortal()
    mavenCentral()
    maven("https://maven.canvasmc.io/public")
}

dependencies {
    compileOnly(gradleApi())
    implementation(libs.cadix.at)
    implementation(libs.cadix.bombe)
    implementation(libs.cadix.bombe.asm)
    implementation(libs.cadix.atlas)
    implementation(libs.asm)
    implementation(libs.asm.tree)
    compileOnly(libs.run.paper)
    userdev(libs.userdev)
}

kotlin {
    jvmToolchain {
        languageVersion = JavaLanguageVersion.of(javaVersion)
    }
    compilerOptions {
        jvmTarget = JvmTarget.JVM_21
        jvmDefault = JvmDefaultMode.NO_COMPATIBILITY
        freeCompilerArgs = listOf("-Xjdk-release=$javaVersion")
    }
}

java {
    withSourcesJar()
}

tasks.withType<Jar>().configureEach {
    manifest {
        attributes(
            "Implementation-Version" to project.version
        )
    }
}

tasks.withType<ProcessResources>().configureEach {
    filteringCharset = Charsets.UTF_8.name()
}

tasks.shadowJar {
    archiveClassifier = ""
    filesMatching("META-INF/*.kotlin_module") {
        duplicatesStrategy = DuplicatesStrategy.INCLUDE
    }
    val prefix = "horizon.libs"
    listOf(
        "org.objectweb.asm",
        "org.cadixdev",
    ).forEach { pack ->
        relocate(pack, "$prefix.$pack")
    }
}

tasks.register("printVersion") {
    description = "Prints the project's version"
    val ver = project.version
    doFirst {
        println(ver)
    }
}

val generatedTestSources = layout.buildDirectory.dir("generated/resources/horizon/test")

val copyUserdevForTests = tasks.register<Copy>("copyUserdevForTests") {
    from(userdevResolvable.map { it.singleFile })
    into(generatedTestSources.map { it.dir("build-data") })
    rename { "userdev.jar" }
}

tasks.processTestResources {
    dependsOn(copyUserdevForTests)
}

sourceSets {
    main {
        blossom.kotlinSources {
            property("jst_version", providers.gradleProperty("jstVersion"))
        }
    }
    test {
        resources.srcDir(generatedTestSources)
    }
}

configurations.shadowRuntimeElements {
    attributes {
        attribute(TargetJvmVersion.TARGET_JVM_VERSION_ATTRIBUTE, javaVersion)
        attribute(GradlePluginApiVersion.GRADLE_PLUGIN_API_VERSION_ATTRIBUTE, named("9.4.0"))
    }
}

testing {
    suites {
        named<JvmTestSuite>("test") {
            useKotlinTest(embeddedKotlinVersion)
            dependencies {
                implementation(libs.junit.jupiter.engine)
                implementation(libs.junit.jupiter.params)
                implementation(libs.junit.platform.launcher)
            }
            targets.configureEach {
                testTask {
                    testLogging {
                        events(TestLogEvent.FAILED)
                        exceptionFormat = TestExceptionFormat.FULL
                    }
                }
            }
        }
    }
}

spotless {
    val overrides = mapOf(
        "ktlint_standard_no-wildcard-imports" to "disabled",
        "ktlint_standard_filename" to "disabled",
        "ktlint_standard_trailing-comma-on-call-site" to "disabled",
        "ktlint_standard_trailing-comma-on-declaration-site" to "disabled",
    )

    val ktlintVer = "1.8.0"

    kotlin {
        ktlint(ktlintVer).editorConfigOverride(overrides)
    }
    kotlinGradle {
        ktlint(ktlintVer).editorConfigOverride(overrides)
    }
}

gradlePlugin {
    plugins.register("horizon") {
        id = "io.canvasmc.horizon"
        displayName = "horizon"
        tags.set(listOf("plugins", "mixin", "minecraft", "canvas"))
        website.set("https://github.com/CraftCanvasMC/Horizon")
        vcsUrl.set("https://github.com/CraftCanvasMC/Horizon")
        implementationClass = "io.canvasmc.horizon.Horizon"
        description = "Gradle plugin for developing plugins using the Horizon framework, allowing for MIXIN and AT usage"
        compatibility {
            features {
                configurationCache = true
                isolatedProjects = true
            }
        }
    }
}

publishing {
    publications {
        withType<MavenPublication>().configureEach {
            pom {
                val repoPath = "CraftCanvasMC/Horizon"
                val repoUrl = "https://github.com/$repoPath"

                name.set("horizon")
                description.set("Gradle plugin for the CanvasMC Horizon project")
                url.set(repoUrl)
                inceptionYear.set("2025")

                licenses {
                    license {
                        name.set("MIT")
                        url.set("$repoUrl/blob/HEAD/LICENSE")
                        distribution.set("repo")
                    }
                }

                issueManagement {
                    system.set("GitHub")
                    url.set("$repoUrl/issues")
                }

                developers {
                    developer {
                        id.set("CanvasMC")
                        name.set("Canvas")
                        url.set("https://github.com/CraftCanvasMC")
                    }
                }

                scm {
                    url.set(repoUrl)
                    connection.set("scm:git:$repoUrl.git")
                    developerConnection.set("scm:git:git@github.com:$repoPath.git")
                }
            }
        }
    }

    repositories {
        maven("https://maven.canvasmc.io/snapshots") {
            name = "canvasSnapshots"
            credentials {
                username = providers.environmentVariable("PUBLISH_USER").orNull
                password = providers.environmentVariable("PUBLISH_TOKEN").orNull
            }
        }
        maven("https://maven.canvasmc.io/releases") {
            name = "canvasReleases"
            credentials {
                username = providers.environmentVariable("PUBLISH_USER").orNull
                password = providers.environmentVariable("PUBLISH_TOKEN").orNull
            }
        }
    }
}
