package dev.zacsweers.repositorylocking

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.isEqualTo
import kotlin.test.Test

internal class RepositoryOrderTest : TestBuild() {
  private val settings = root.resolve("settings.gradle")
  private val build = root.resolve("build.gradle")

  @Test
  fun regenerationRejectsThePluginPortalBeforeCentralEvenWithoutLookups() {
    settings.writeText(
      """
      pluginManagement {
        repositories {
          $pluginRepository
          gradlePluginPortal()
          google()
          mavenCentral()
        }
      }
      $plugin
      repositoryLocking { requireContentFilters.set(true) }
      """
        .trimIndent(),
    )
    build.writeText("tasks.register('resolve')")

    val flags = arrayOf("--offline", "--isolated-projects", "--configuration-cache-problems=fail")
    runner(*flags).build()
    val failure = runner(*flags, "-PregenerateLocks").buildAndFail()
    assertThat(failure.output).contains("pluginManagement.repositories")
    assertThat(failure.output).contains("mavenCentral() before gradlePluginPortal()")
    assertThat(failure.output).contains("redirect")
  }

  @Test
  fun regenerationChecksRepositoryOrderWithinEachHandler() {
    settings.writeText(
      """
      pluginManagement {
        repositories {
          $pluginRepository
          gradlePluginPortal()
        }
      }
      $plugin
      dependencyResolutionManagement { repositories { mavenCentral() } }
      """
        .trimIndent(),
    )
    val library = root.resolve("local").writePom("example", "lib", "1")
    library.resolve("lib-1.jar").writeEmptyJar()
    build.writeText(
      "repositories { maven { url = uri('local') } }\n" + resolveBuild("libraries 'example:lib:1'"),
    )
    runner("--offline", "-PregenerateLocks").build()
    val original = lock.readText()
    assertThat(original).contains("file:./local")

    build.writeText(
      """
      repositories {
        maven { url = uri("https://plugins.gradle.org/m2/") }
        mavenCentral()
      }
      tasks.register('resolve')
      """
        .trimIndent(),
    )
    runner("--offline", "-PregenerateLocks=false").build()
    val failure = runner("--offline", "-PregenerateLocks=true").buildAndFail()
    assertThat(failure.output).contains("project ':'")
    assertThat(lock.readText()).isEqualTo(original)
  }

  @Test
  fun removedRepositoriesHaveStableOrder() {
    // These repository IDs have the same hash, so set iteration can follow resolution order.
    root.resolve("Aa").writePom("example", "lib", "1").resolve("lib-1.jar").writeEmptyJar()
    root.resolve("BB").writePom("example", "lib", "2").resolve("lib-2.jar").writeEmptyJar()
    settings.writeText(settingsPlugin)
    build.writeText(
      """
      repositories {
        maven { url = uri("Aa") }
        maven { url = uri("BB") }
      }
      def versions = providers.gradleProperty("reverse").isPresent() ? [2, 1] : [1, 2]
      for (version in versions) {
        configurations.detachedConfiguration(dependencies.create("example:lib:" + version)).resolve()
      }
      repositories.clear()
      tasks.register("resolve")
      """
        .trimIndent(),
    )

    val args = arrayOf("--offline", "-PregenerateLocks")
    runner(*args).build()
    val original = readOutputs()
    val report = reports.resolve("resolutions.txt")
    assertThat(original.getValue(report)).contains("example:lib -> file:./Aa")
    assertThat(original.getValue(report)).contains("example:lib -> file:./BB")

    runner(*args, "-Preverse").build()
    assertThat(readOutputs()).isEqualTo(original)
  }

  @Test
  fun regenerationUsesTheActiveRepositoryOrder() {
    settings.writeText(settingsPlugin)
    build.writeText(
      """
      repositories {
        gradlePluginPortal()
        mavenCentral()
        clear()
        mavenCentral()
        gradlePluginPortal()
      }
      tasks.register('resolve')
      """
        .trimIndent(),
    )

    runner("--offline", "-PregenerateLocks").build()
  }
}
