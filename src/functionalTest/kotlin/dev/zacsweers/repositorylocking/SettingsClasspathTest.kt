package dev.zacsweers.repositorylocking

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.isEqualTo
import kotlin.test.Test

/** Gradle resolves the settings classpath before it applies the locking plugin. */
internal class SettingsClasspathTest : TestBuild() {
  private val settings = root.resolve("settings.gradle")
  private val property = "org.gradle.incubating.reset-buildscript-classpath.disabled"
  private val flags =
    arrayOf("--offline", "--isolated-projects", "--configuration-cache-problems=fail")

  init {
    root.resolve("build.gradle").writeText("tasks.register('resolve')")
  }

  @Test
  fun missingOrDisabledRetentionLeavesTheLockfileUntouched() {
    settings.writeText(settingsPlugin)
    lock.parentFile.mkdirs()
    lock.writeText("# repository-locks v1\n")

    for (option in listOf(emptyArray<String>(), arrayOf("-D$property=false"))) {
      val failure = runnerWithoutClasspathFlag(*flags, "-PregenerateLocks", *option).buildAndFail()
      assertThat(failure.output).contains("-PregenerateLocks")
      assertThat(failure.output).contains("-D$property=true")
      assertThat(lock.readText()).isEqualTo("# repository-locks v1\n")
    }
  }

  @Test
  fun settingThePropertyDuringResolutionIsTooLate() {
    settings.writeText(
      """
      $pluginManagement
      buildscript {
        configurations.classpath.incoming.beforeResolve {
          System.setProperty("$property", "true")
        }
      }
      $plugin
      """
        .trimIndent(),
    )

    // Keep the system property change in a separate TestKit daemon.
    val failure =
      runnerWithoutClasspathFlag(*flags, "-PregenerateLocks")
        .withTestKitDir(root.resolve("late-property"))
        .buildAndFail()
    assertThat(failure.output).contains("before Gradle resolves the settings plugins")
    assertThat(failure.output).contains("-D$property=true")
  }

  @Test
  fun generatedFiltersLoadTheSettingsPluginAlongsideASiblingFromAnotherRepository() {
    val tools = root.resolve("tools")
    val implementation = mavenCoordinates("dev.zacsweers.tools", "helper", "1")
    tools.writePom(
      "sample.tool",
      "sample.tool.gradle.plugin",
      "1",
      packaging = "pom",
      body = "<dependencies><dependency>$implementation</dependency></dependencies>",
    )
    tools.writePom("dev.zacsweers.tools", "helper", "1").resolve("helper-1.jar").writeEmptyJar()

    val plugins =
      """
      plugins {
        id("dev.zacsweers.repository-locking") version "$PLUGIN_UNDER_TEST_VERSION"
        id("sample.tool") version "1" apply false
      }
      repositoryLocking {
        requireContentFilters.set(true)
        clearContentFiltersOnRegeneration.set(true)
      }
      """
        .trimIndent()

    settings.writeText(
      """
      pluginManagement {
        repositories {
          $pluginRepository
          maven { url = uri("tools") }
        }
      }
      $plugins
      """
        .trimIndent(),
    )

    val generate =
      flags + arrayOf("-PregenerateLocks", "-D$property=true", "-PgroovyRepositoryFilters")
    runnerWithoutClasspathFlag(*generate).build()

    val sources = reports.resolve("resolutions.txt").readText()
    val id = "dev.zacsweers.repository-locking"
    assertThat(sources).contains("pluginManagement $id:$id.gradle.plugin ->")
    assertThat(sources).contains("pluginManagement dev.zacsweers:gradle-repository-locking ->")
    assertThat(sources)
      .contains("pluginManagement sample.tool:sample.tool.gradle.plugin -> file:./tools")
    assertThat(sources).contains("pluginManagement dev.zacsweers.tools:helper -> file:./tools")

    val filters = reports.resolve("repositories.gradle").readText()
    lock.delete()
    settings.writeText("$filters\n$plugins")
    runnerWithoutClasspathFlag(*flags).build()
    assertThat(runnerWithoutClasspathFlag(*flags).build().output)
      .contains("Reusing configuration cache.")

    runnerWithoutClasspathFlag(*generate).build()
    assertThat(reports.resolve("repositories.gradle").readText()).isEqualTo(filters)
    assertThat(reports.resolve("resolutions.txt").readText()).isEqualTo(sources)
  }
}
