package dev.zacsweers.repositorylocking

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import kotlin.test.Test

/** Verifies repository lookups when the build supplies the filters itself. */
internal class ContentFiltersTest : TestBuild() {
  @Test
  fun settingsAcceptExclusiveAndRegularIncludesWithoutALockfile() {
    val core = mavenCoordinates("example", "core", "1")
    publish("apps", "app", "<dependencies><dependency>$core</dependency></dependencies>")
    publish("libraries", "core")
    publish("unfiltered", "core")

    MavenServer(root).use { server ->
      root
        .resolve("settings.gradle.kts")
        .writeText(
          """
          $pluginManagement
          $plugin
          repositoryLocking { requireContentFilters.set(true) }
          dependencyResolutionManagement {
            repositories {
              maven { url = uri("${server.url("unfiltered")}") }
              exclusiveContent {
                forRepository { maven { url = uri("apps") } }
                filter { includeModule("example", "app") }
              }
              maven {
                url = uri("libraries")
                content { includeModule("example", "core") }
              }
            }
          }
          """
            .trimIndent(),
        )
      root.resolve("build.gradle").writeText(resolveBuild("libraries 'example:app:1'"))

      val flags = arrayOf("--isolated-projects", "--configuration-cache-problems=fail")
      runner(*flags).build()
      assertThat(runner(*flags).build().output).contains("Reusing configuration cache.")

      assertThat(root.resolve("build/libs").list()?.sorted())
        .isEqualTo(listOf("app-1.jar", "core-1.jar"))
      assertThat(server.requests).isEmpty()
      assertThat(lock.exists()).isFalse()
    }
  }

  @Test
  fun switchingRepositoriesWithTheSameIncludeRequiresALockfileUpdate() {
    publish("original", "lib")
    publish("replacement", "lib")
    root
      .resolve("settings.gradle")
      .writeText(
        """
        $pluginManagement
        $plugin
        repositoryLocking {
          requireContentFilters.set(providers.gradleProperty("filtersOnly").isPresent())
        }
        """
          .trimIndent(),
      )
    root
      .resolve("build.gradle")
      .writeText(
        """
        repositories {
          maven {
            url = uri(providers.gradleProperty("sourceRepo").getOrElse("original"))
            content { includeGroup("example") }
          }
        }
        """
          .trimIndent() + "\n" + resolveBuild("libraries 'example:lib:1'"),
      )

    val flags = arrayOf("--offline", "--isolated-projects", "--configuration-cache-problems=fail")
    val replacement = "-PsourceRepo=replacement"
    runner(*flags, "-PfiltersOnly", "-PregenerateLocks").build()
    assertThat(lock.readText()).contains("repository\tfile:./original")

    assertThat(runner(*flags, replacement).buildAndFail().output).contains("example:lib:1")
    runner(*flags, replacement, "-PfiltersOnly").build()

    // The lockfile must not be a configuration cache input in this mode.
    lock.writeText("invalid lockfile")
    val replay = runner(*flags, replacement, "-PfiltersOnly").build()
    assertThat(replay.output).contains("Reusing configuration cache.")
    assertThat(lock.readText()).isEqualTo("invalid lockfile")
  }

  @Test
  fun anUnconfiguredPluginStillRequiresALockfile() {
    root.resolve("settings.gradle").writeText(settingsPlugin)
    root.resolve("build.gradle").writeText("tasks.register('resolve')")

    assertThat(runner("--offline").buildAndFail().output).contains("gradle/repositories.lock")
  }

  @Test
  fun projectSkipsUnfilteredAndExcludeOnlyRepositories() {
    root.resolve("settings.gradle").writeText(pluginManagement)
    publish("unfiltered", "lib")
    publish("excludeOnly", "lib")

    MavenServer(root).use { server ->
      root
        .resolve("build.gradle")
        .writeText(
          """
          $plugin
          repositoryLocking { requireContentFilters.set(true) }
          repositories {
            ${server.repository("unfiltered")}
            ${server.repository("excludeOnly", "content { excludeGroup('other') }")}
          }
          """
            .trimIndent() + "\n" + resolveBuild("libraries 'example:lib:1'"),
        )

      val failure = runner("--configuration-cache").buildAndFail()
      assertThat(failure.output).contains("example:lib:1")
      assertThat(server.requests).isEmpty()
    }
  }

  private fun publish(repository: String, module: String, body: String = "") {
    val dir = root.resolve(repository).writePom("example", module, "1", body = body)
    dir.resolve("$module-1.jar").writeEmptyJar()
  }
}
