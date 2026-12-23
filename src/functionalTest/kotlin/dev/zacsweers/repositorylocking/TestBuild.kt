package dev.zacsweers.repositorylocking

import com.autonomousapps.kit.AbstractGradleProject
import com.autonomousapps.kit.GradleBuilder
import java.io.File
import org.gradle.testkit.runner.GradleRunner
import org.gradle.util.GradleVersion

/** A TestKit build that resolves the plugin from the test repository. */
internal abstract class TestBuild : AbstractGradleProject() {
  protected val root = rootDir.toFile().absoluteFile
  protected val lock = root.resolve("gradle/repositories.lock")
  protected val reports = root.resolve("build/reports/repository-locking")

  private val pluginUrl = File(FUNC_TEST_REPO).toURI().toASCIIString().trimEnd('/')
  private val pluginId = "dev.zacsweers.repository-locking"
  protected val pluginRepository = """maven { url = uri("$pluginUrl") }"""
  protected val pluginManagement = "pluginManagement { repositories { $pluginRepository } }"
  protected val plugin = """plugins { id("$pluginId") version "$PLUGIN_UNDER_TEST_VERSION" }"""
  protected val settingsPlugin = "$pluginManagement\n$plugin"
  protected val lockingPluginResolutions =
    listOf(
      "pluginManagement dev.zacsweers:gradle-repository-locking -> $pluginUrl",
      "pluginManagement $pluginId:$pluginId.gradle.plugin -> $pluginUrl",
    )

  private val gradleVersion =
    System.getProperty("testGradleVersion")?.let(GradleVersion::version) ?: GradleVersion.current()

  protected fun readOutputs(lockfile: File = lock, directory: File = reports): Map<File, String> {
    val filters = directory.resolve("repositories.gradle.kts")
    val resolutions = directory.resolve("resolutions.txt")
    return listOf(lockfile, filters, resolutions).associateWith { it.readText() }
  }

  protected fun runner(vararg flags: String): GradleRunner =
    if ("-PregenerateLocks" in flags || "-PregenerateLocks=true" in flags) {
      runnerWithoutClasspathFlag(
        "-Dorg.gradle.incubating.reset-buildscript-classpath.disabled=true",
        *flags,
      )
    } else {
      runnerWithoutClasspathFlag(*flags)
    }

  protected fun runnerWithoutClasspathFlag(vararg flags: String): GradleRunner =
    GradleBuilder.runner(gradleVersion, root, "resolve", *flags)
}

// The task input triggers resolution even with the configuration cache enabled.
internal fun resolveBuild(dependencies: String): String =
  """
  configurations { libraries }
  dependencies { $dependencies }
  tasks.register('resolve', Sync) {
    from configurations.libraries
    into layout.buildDirectory.dir('libs')
  }
"""
    .trimIndent()
