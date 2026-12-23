package dev.zacsweers.repositorylocking

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.doesNotContain
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import kotlin.test.Test

internal class RegenerationTest : TestBuild() {
  private val settings = root.resolve("settings.gradle")
  private val build = root.resolve("build.gradle")
  private val resolutions = reports.resolve("resolutions.txt")
  private val flags =
    arrayOf("--offline", "--isolated-projects", "--configuration-cache-problems=fail")

  @Test
  fun dryRunCannotOverwriteRepositoryLocks() {
    publish("libraries", "example", "lib")
    settings.writeText(settingsPlugin)
    build.writeText(
      "repositories { maven { url = uri('libraries') } }\n" +
        resolveBuild("libraries 'example:lib:1'"),
    )

    val args = arrayOf("--offline", "--no-configuration-cache")
    runner(*args, "-PregenerateLocks").build()
    val original = readOutputs()
    assertThat(original.getValue(resolutions)).contains("example:lib")

    for (option in listOf("--dry-run", "--task-graph")) {
      val failure = runner(*args, "-PregenerateLocks", option).buildAndFail()
      assertThat(failure.output).contains("Cannot use $option with -PregenerateLocks")
      assertThat(readOutputs()).isEqualTo(original)
    }

    runner(*args, "--dry-run").build()
  }

  @Test
  fun dryRunFailsBeforeCheckingTheSettingsClasspath() {
    settings.writeText(settingsPlugin)

    val failure = runnerWithoutClasspathFlag(*flags, "-m", "-PregenerateLocks=true").buildAndFail()
    assertThat(failure.output).contains("Cannot use --dry-run with -PregenerateLocks")
    assertThat(lock.exists()).isFalse()
    assertThat(reports.exists()).isFalse()
  }

  @Test
  fun rootSettingsFailurePreservesIncludedBuildOutputs() {
    val tools =
      createToolsBuild(
        "repositories { maven { url = uri('libraries') } }\n" +
          resolveBuild("libraries 'example:tool:1'"),
      )
    publish("tools/libraries", "example", "tool")

    settings.writeText(
      """
      pluginManagement {
        includeBuild("tools")
        repositories { $pluginRepository }
      }
      $plugin
      if (providers.gradleProperty("failSettings").isPresent()) {
        throw new GradleException("Root settings failed")
      }
      """
        .trimIndent(),
    )
    build.writeText(
      "tasks.register('resolve') { dependsOn gradle.includedBuild('tools').task(':resolve') }",
    )

    runner(*flags, "-PregenerateLocks").build()

    val includedLock = tools.resolve("gradle/repositories.lock")
    val includedReports = tools.resolve("build/reports/repository-locking")
    val report = includedReports.resolve("resolutions.txt")
    val original = readOutputs(includedLock, includedReports)
    assertThat(original.getValue(report)).contains("example:tool")

    val failure =
      runner(*flags, "-PregenerateLocks", "-PfailSettings", "-PgroovyRepositoryFilters")
        .buildAndFail()
    assertThat(failure.output).contains("Root settings failed")

    assertThat(readOutputs(includedLock, includedReports)).isEqualTo(original)
    assertThat(includedReports.resolve("repositories.gradle").exists()).isFalse()
  }

  @Test
  fun rootTaskFailureDoesNotCreateOutputsWhenOnlyTheIncludedBuildRecords() {
    val tools = createToolsBuild()
    settings.writeText("includeBuild('tools')")
    build.writeText(
      """
      tasks.register('resolve') {
        dependsOn gradle.includedBuild('tools').task(':resolve')
        doLast { throw new GradleException("Root task failed") }
      }
      """
        .trimIndent(),
    )

    val failure =
      runner("--offline", "--no-configuration-cache", "-PregenerateLocks").buildAndFail()
    assertThat(failure.output).contains("Root task failed")
    assertThat(tools.resolve("gradle/repositories.lock").exists()).isFalse()
    assertThat(tools.resolve("build/reports/repository-locking").exists()).isFalse()
  }

  @Test
  fun rootDynamicVersionRejectionPreventsIncludedBuildWrites() {
    val tools = createToolsBuild()
    settings.writeText("$settingsPlugin\nincludeBuild('tools')")

    publish("libraries", "example", "lib")
    root.resolve("libraries/example/lib").writeMavenVersionListing("1")
    build.writeText(
      "repositories { maven { url = uri('libraries') } }\n" +
        resolveBuild("libraries 'example:lib:+'"),
    )

    val failure = runner(*flags, ":tools:resolve", "-PregenerateLocks").buildAndFail()
    assertThat(failure.output).contains("dynamic version selectors")
    assertThat(failure.output).contains("example:lib:+")
    assertThat(tools.resolve("gradle/repositories.lock").exists()).isFalse()
    assertThat(tools.resolve("build/reports/repository-locking").exists()).isFalse()
  }

  @Test
  fun regenerationRejectsEvenAnUnusedFilteredMavenLocalInPluginManagement() {
    settings.writeText(
      """
      pluginManagement {
        repositories {
          $pluginRepository
          mavenLocal {
            name = "developer"
            content { includeGroup("unused") }
          }
        }
      }
      $plugin
      repositoryLocking {
        requireContentFilters.set(true)
        clearContentFiltersOnRegeneration.set(true)
      }
      """
        .trimIndent(),
    )
    build.writeText("tasks.register('resolve')")
    lock.parentFile.mkdirs()
    val original = "# repository-locks v1\n"
    lock.writeText(original)

    val failure = runner(*flags, "-PregenerateLocks").buildAndFail()
    assertThat(failure.output).contains("mavenLocal()")
    assertThat(failure.output).contains("pluginManagement.repositories")
    assertThat(failure.output).contains("-PallowMavenLocalForLocking")
    assertThat(lock.readText()).isEqualTo(original)

    runner(*flags, "-PregenerateLocks", "-PallowMavenLocalForLocking").build()
    assertThat(resolutions.readLines()).isEqualTo(lockingPluginResolutions)
    runner(*flags).build()
    assertThat(runner(*flags).build().output).contains("Reusing configuration cache.")
  }

  @Test
  fun clearingExclusiveFiltersRequiresBothOptInAndRegeneration() {
    publish("tools", "example.tools", "cli")
    settings.writeText(
      """
      $pluginManagement
      $plugin
      repositoryLocking {
        requireContentFilters.set(true)
        if (providers.gradleProperty("clear").isPresent()) {
          clearContentFiltersOnRegeneration.set(true)
        }
      }
      dependencyResolutionManagement {
        repositories {
          exclusiveContent {
            forRepository { maven { url = uri("libraries") } }
            filter { includeGroupAndSubgroups("example") }
          }
          maven {
            url = uri("tools")
            content { includeGroup("other") }
          }
        }
      }
      """
        .trimIndent(),
    )
    build.writeText(resolveBuild("libraries 'example.tools:cli:1'"))

    val restricted = runner(*flags, "-PregenerateLocks").buildAndFail()
    assertThat(restricted.output).contains("example.tools:cli:1")

    runner(*flags, "-Pclear", "-PregenerateLocks", "-PgroovyRepositoryFilters").build()
    assertThat(resolutions.readLines())
      .isEqualTo(
        listOf("dependencyResolutionManagement example.tools:cli -> file:./tools") +
          lockingPluginResolutions,
      )

    val normal = runner(*flags, "-Pclear", "-PregenerateLocks=false").buildAndFail()
    assertThat(normal.output).contains("example.tools:cli:1")

    val filters = reports.resolve("repositories.gradle").readText()
    assertThat(filters).contains("pluginManagement {")
    lock.delete()

    // Keep the plugins block between the two generated settings blocks.
    settings.writeText(
      filters.replace(
        "dependencyResolutionManagement {",
        """
        $plugin
        repositoryLocking { requireContentFilters.set(true) }
        dependencyResolutionManagement {
        """
          .trimIndent(),
      ),
    )
    runner(*flags).build()
  }

  @Test
  fun detachedResolutionDuringProjectEvaluationPreservesSnapshotsOnly() {
    publish("snapshots", "example", "cli")
    publish("tools", "example", "cli")
    settings.writeText(
      "$settingsPlugin\nrepositoryLocking { clearContentFiltersOnRegeneration.set(true) }",
    )
    build.writeText(
      """
      repositories {
        maven {
          url = uri("snapshots")
          mavenContent { snapshotsOnly() }
        }
        maven { url = uri("tools") }.content { excludeModule("example", "cli") }
      }
      configurations.detachedConfiguration(dependencies.create("example:cli:1")).resolve()
      tasks.register("resolve")
      """
        .trimIndent(),
    )

    runner(*flags, "-PregenerateLocks").build()
    assertThat(resolutions.readLines())
      .isEqualTo(lockingPluginResolutions + "project:: example:cli -> file:./tools")
  }

  @Test
  fun unusedProjectRepositoriesCanSupplyNewDependenciesOnTheNextRegeneration() {
    publish("libraries", "example", "lib")
    publish("tools", "tools", "cli")
    settings.writeText(pluginManagement)
    val setup =
      """
      $plugin
      repositoryLocking {
        requireContentFilters.set(true)
        clearContentFiltersOnRegeneration.set(true)
      }
      """
        .trimIndent()
    val repositories =
      """
      repositories {
        maven { url = uri("libraries") }
        maven { url = uri("tools") }
      }
      """
        .trimIndent()
    val library = resolveBuild("libraries 'example:lib:1'")
    build.writeText("$setup\n$repositories\n$library")
    runnerWithoutClasspathFlag(*flags, "-PregenerateLocks", "-PgroovyRepositoryFilters").build()
    val filters = reports.resolve("repositories.gradle").readText()
    assertThat(filters).contains("""excludeGroupByRegex(".*")""")
    assertThat(lock.readText()).doesNotContain("file:./tools")

    lock.delete()
    build.writeText("$setup\n$filters\n$library")
    runner(*flags).build()
    assertThat(runner(*flags).build().output).contains("Reusing configuration cache.")

    val both = resolveBuild("libraries 'example:lib:1', 'tools:cli:1'")
    build.writeText("$setup\n$filters\n$both")
    assertThat(runner(*flags).buildAndFail().output).contains("tools:cli:1")

    runnerWithoutClasspathFlag(*flags, "-PregenerateLocks").build()
    assertThat(resolutions.readText()).contains("project:: tools:cli -> file:./tools")
  }

  @Test
  fun keepingAnUnusedRepositoryPreservesItsUrlWithoutAllowingLookups() {
    publish("libraries", "example", "lib")
    publish("tools", "tools", "cli")

    MavenServer(root).use { server ->
      val tools = server.url("tools")
      settings.writeText(
        """
        $pluginManagement
        $plugin
        repositoryLocking {
          keepRepositories.add("$tools/")
          keepRepositories.add("${server.url("undeclared")}")
        }
        dependencyResolutionManagement {
          repositories {
            maven { url = uri("libraries") }
            maven { url = uri("$tools") }
            ${server.repository("unused")}
          }
        }
        """
          .trimIndent(),
      )
      build.writeText(resolveBuild("libraries 'example:lib:1'"))
      runner("-PregenerateLocks", "-PgroovyRepositoryFilters").build()

      val filters = reports.resolve("repositories.gradle").readText()
      assertThat(filters).contains(tools)
      assertThat(filters).doesNotContain(server.url("unused"))
      assertThat(filters).doesNotContain(server.url("undeclared"))
      assertThat(lock.readText()).doesNotContain(tools)
      assertThat(resolutions.readLines())
        .isEqualTo(
          listOf("dependencyResolutionManagement example:lib -> file:./libraries") +
            lockingPluginResolutions,
        )

      // The exported script must block lookups even when the plugin is removed.
      settings.writeText(filters)
      build.writeText(resolveBuild("libraries 'tools:cli:1'"))
      assertThat(runner().buildAndFail().output).contains("tools:cli:1")
      assertThat(server.requests).isEmpty()
    }
  }

  private fun createToolsBuild(script: String = "tasks.register('resolve')") =
    root.resolve("tools").apply {
      mkdir()
      resolve("settings.gradle").writeText(settingsPlugin)
      resolve("build.gradle").writeText(script)
    }

  private fun publish(repository: String, group: String, module: String) {
    val directory = root.resolve(repository).writePom(group, module, "1")
    directory.resolve("$module-1.jar").writeEmptyJar()
  }
}
