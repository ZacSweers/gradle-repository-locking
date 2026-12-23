package dev.zacsweers.repositorylocking

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import org.gradle.api.flow.FlowAction
import org.gradle.api.flow.FlowParameters
import org.gradle.api.logging.Logging
import org.gradle.api.provider.Property
import org.gradle.api.provider.SetProperty
import org.gradle.api.services.BuildService
import org.gradle.api.services.BuildServiceParameters
import org.gradle.api.services.ServiceReference
import org.gradle.api.tasks.Input

internal abstract class Recording : BuildService<BuildServiceParameters.None>, AutoCloseable {
  // Only the plugin can inject the resolution services needed to create the listener.
  private var listener: Recorder? = null

  val recorder: Recorder
    get() = checkNotNull(listener) { "Repository recording has not started." }

  fun attach(recorder: Recorder) {
    check(listener == null) { "Repository recording already started." }
    listener = recorder
    recorder.start()
  }

  // Gradle closes the service even if configuration fails before the finish action runs.
  override fun close() {
    listener?.close()
  }
}

// A task could run too early, before another task resolves a configuration.
internal abstract class FinishRecording : FlowAction<FinishRecording.Parameters> {
  interface Parameters : FlowParameters {
    @get:ServiceReference val recording: Property<Recording>
    @get:Input val success: Property<Boolean>
    @get:Input val lockfile: Property<File>
    @get:Input val reports: Property<File>
    @get:Input val dsl: Property<RepositoryDsl>
    @get:Input val excludedPrefixes: SetProperty<String>
    @get:Input val keepRepositories: SetProperty<String>
    @get:Input val keepAllRepositories: Property<Boolean>
  }

  override fun execute(parameters: Parameters) {
    if (!parameters.success.get()) {
      return
    }

    val recorder = parameters.recording.get().recorder

    try {
      prepareOutputs(recorder, parameters)
    } catch (failure: Exception) {
      recorder.markRecordingFailed()
      throw failure
    }
  }

  private fun prepareOutputs(recorder: Recorder, parameters: Parameters) {
    val recorded = recorder.finish()
    val observations = recorded.observations
    val rules = minimize(observations, parameters.excludedPrefixes.get())

    val lockfile = parameters.lockfile.get()
    val text = writeLock(rules)
    val dsl = parameters.dsl.get()
    val export =
      rules.withUnusedRepositories(
        recorded.declarations,
        parameters.keepRepositories.get(),
        parameters.keepAllRepositories.get(),
      )
    val filters = dsl.render(export, recorded.declarations.keys)
    val directory = parameters.reports.get()

    recorder.onBuildTreeSuccess {
      val reportFile = directory.resolve("resolutions.txt")
      val filterFile = directory.resolve(dsl.fileName)

      reportFile.replaceWith(resolutionReport(observations))
      filterFile.replaceWith(filters)

      // Switching languages must not leave an outdated set of filters beside the current one.
      for (other in RepositoryDsl.entries) {
        if (other != dsl) {
          Files.deleteIfExists(directory.resolve(other.fileName).toPath())
        }
      }

      lockfile.replaceWith(text)

      Logging.getLogger(FinishRecording::class.java)
        .lifecycle(
          """
          Recorded ${observations.size} repository mappings in $lockfile
          Wrote repository filters to $filterFile
          Wrote resolution report to $reportFile
          """
            .trimIndent(),
        )
    }
  }
}

private fun resolutionReport(observations: Set<Observation>): String = buildString {
  // Grouping by module preserves the repository search order for each coordinate.
  val byModule = observations.groupBy { it.scope to it.module }

  for ((key, sources) in byModule) {
    val (scope, module) = key
    val coordinate = "$scope ${module.group}:${module.name}"

    for (source in sources) {
      appendLine("$coordinate -> ${source.repository}")
    }

    if (sources.size > 1) {
      appendLine("# Multiple sources for $coordinate")
    }
  }
}

/** Atomically replaces this file once the new contents have been written. */
private fun File.replaceWith(text: String) {
  Files.createDirectories(parentFile.toPath())
  val temporary = Files.createTempFile(parentFile.toPath(), name, ".tmp")

  try {
    Files.writeString(temporary, text)
    Files.move(temporary, toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
  } finally {
    Files.deleteIfExists(temporary)
  }
}
