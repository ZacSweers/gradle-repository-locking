package dev.zacsweers.repositorylocking

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import kotlin.test.Test

/** Exercises Kotlin settings accessors and a shared repository handler across isolated projects. */
internal class SettingsDslTest : TestBuild() {
  @Test
  fun pluginManagementCanRetainTheSettingsClasspathOnlyDuringRegeneration() {
    publish("scripts", "sample:helper:1")
    root.resolve("build.gradle.kts").writeText("""tasks.register("resolve")""")
    root
      .resolve("settings.gradle.kts")
      .writeText(
        """
        pluginManagement {
          val regenerate = providers.gradleProperty("regenerateLocks").orNull
          if (regenerate == "" || regenerate == "true") {
            System.setProperty("org.gradle.incubating.reset-buildscript-classpath.disabled", "true")
          }
          repositories { $pluginRepository }
        }
        buildscript {
          repositories {
            maven {
              name = "scripts"
              url = uri("scripts")
            }
          }
          dependencies { classpath("sample:helper:1") }
        }
        $plugin
        """
          .trimIndent(),
      )

    val flags = arrayOf("--offline", "--isolated-projects", "--configuration-cache-problems=fail")
    runnerWithoutClasspathFlag(*flags, "-PregenerateLocks").build()
    assertThat(reports.resolve("resolutions.txt").readLines())
      .isEqualTo(lockingPluginResolutions + "settings.buildscript sample:helper -> file:./scripts")

    runnerWithoutClasspathFlag(*flags, "-PregenerateLocks=false").build()
  }

  @Test
  fun sharedModuleCanResolveFromBothLockedRepositories() {
    val settings = root.resolve("settings.gradle.kts")
    settings.writeText(
      """
      $settingsPlugin
      repositoryLocking { additionalExcludedSingleSegmentGroupPrefixes.add("me") }
      include("legacy", "current")
      dependencyResolutionManagement {
        repositories {
          maven { url = uri(providers.gradleProperty("primary").get()) }
          maven { url = uri(providers.gradleProperty("secondary").get()) }
        }
      }
    """
        .trimIndent(),
    )

    // Each project resolves a different version of the shared module from its own repository.
    project(
      "legacy",
      "first",
      "sample.tools:shared:1",
      "sample.tools:alpha:1",
      "sample.tools:beta:1",
      "me.demo:app:1",
      "org.apache:one:1",
      "org.junit:two:1",
    )
    project("current", "second", "sample.tools:shared:2")
    publish("replacement", "sample.tools:shared:2")

    MavenServer(root).use { server ->
      fun buildRunner(vararg args: String, secondary: String = "second") =
        runner(
          "-Pprimary=${server.url("first")}",
          "-Psecondary=${server.url(secondary)}",
          "--isolated-projects",
          "--configuration-cache-problems=fail",
          *args,
        )

      buildRunner("-PregenerateLocks").build()
      val rules = lock.readLines()
      assertThat(rules).contains("PREFIX\tme.demo")
      assertThat(rules).contains("PREFIX\torg.apache")
      assertThat(rules).contains("PREFIX\torg.junit")
      assertThat(rules).contains("MODULE\tsample.tools\talpha")
      assertThat(rules).contains("MODULE\tsample.tools\tbeta")
      assertThat(rules.count { it == "MODULE\tsample.tools\tshared" }).isEqualTo(2)

      buildRunner().build()
      assertThat(buildRunner().build().output).contains("Reusing configuration cache.")

      // A repository's URL determines its identity even when its name and position stay the same.
      server.requests.clear()
      val failure = buildRunner(secondary = "replacement").buildAndFail()
      assertThat(failure.output).contains("sample.tools:shared:2")
      assertThat(server.requests.filter { it.startsWith("/replacement/") }).isEmpty()

      // A shared Groovy repository variable must work for both private and shared modules.
      buildRunner("-PregenerateLocks", "-PgroovyRepositoryFilters").build()
      val groovy = reports.resolve("repositories.gradle").readText()

      settings.delete()
      lock.delete()
      root.resolve("settings.gradle").writeText("$groovy\ninclude('legacy', 'current')")
      buildRunner("--offline").build()
    }
  }

  private fun project(name: String, repository: String, vararg dependencies: String) {
    dependencies.forEach { publish(repository, it) }

    val projectDir = root.resolve(name)
    projectDir.mkdir()
    projectDir
      .resolve("build.gradle")
      .writeText(resolveBuild(dependencies.joinToString("; ") { "libraries '$it'" }))
  }

  private fun publish(repository: String, coordinates: String) {
    val (group, module, version) = coordinates.split(':')
    val dir = root.resolve(repository).writePom(group, module, version)
    dir.resolve("$module-$version.jar").writeEmptyJar()
  }
}
