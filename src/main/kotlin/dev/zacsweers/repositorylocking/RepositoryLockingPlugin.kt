package dev.zacsweers.repositorylocking

import java.io.File
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import javax.inject.Inject
import org.gradle.api.GradleException
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.artifacts.Configuration
import org.gradle.api.artifacts.ConfigurationContainer
import org.gradle.api.artifacts.dsl.RepositoryHandler
import org.gradle.api.artifacts.repositories.ArtifactRepository
import org.gradle.api.artifacts.repositories.MavenArtifactRepository
import org.gradle.api.file.Directory
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.flow.FlowProviders
import org.gradle.api.flow.FlowScope
import org.gradle.api.initialization.Settings
import org.gradle.api.initialization.dsl.ScriptHandler
import org.gradle.api.internal.artifacts.ivyservice.ivyresolve.strategy.VersionSelectorScheme
import org.gradle.api.internal.artifacts.mvnsettings.LocalMavenRepositoryLocator
import org.gradle.api.invocation.Gradle
import org.gradle.api.logging.Logging
import org.gradle.api.model.ObjectFactory
import org.gradle.api.plugins.PluginAware
import org.gradle.api.provider.Property
import org.gradle.api.provider.Provider
import org.gradle.api.provider.SetProperty
import org.gradle.api.provider.ValueSource
import org.gradle.api.provider.ValueSourceParameters
import org.gradle.internal.resource.local.FileResourceRepository
import org.gradle.util.GradleVersion

private const val COVERED_BY_SETTINGS = "dev.zacsweers.repository-locking.coveredBySettings"
private const val SUPPRESS_VERSION_WARNING = "repositoryLocking.suppressGradleVersionWarning"
private const val KEEP_CLASSPATH = "org.gradle.incubating.reset-buildscript-classpath.disabled"

/** Controls how the plugin generates filters and restricts repository lookups. */
public interface RepositoryLockingExtension {
  /**
   * When enabled, each lookup must match an include rule in `content` or `exclusiveContent`. The
   * plugin ignores the lockfile. Set this before declaring repositories. Defaults to false.
   */
  public val requireContentFilters: Property<Boolean>

  /**
   * URLs or built-in names of repositories to keep in the generated script even if they supplied no
   * dependencies. The script blocks all lookups at unused repositories.
   */
  public val keepRepositories: SetProperty<String>

  /**
   * Clears group, module, and version filters during `-PregenerateLocks`. This includes handwritten
   * filters and can expose private dependency names to public repositories. The generated script
   * keeps unused repositories for the next run. Defaults to false.
   */
  public val clearContentFiltersOnRegeneration: Property<Boolean>

  /**
   * Single-segment prefixes that need a narrower rule. For example, adding `me` prevents the plugin
   * from generating one rule that allows all its subgroups.
   */
  public val additionalExcludedSingleSegmentGroupPrefixes: SetProperty<String>
}

/** Restricts repository lookups in one project or, when applied in settings, the whole build. */
public abstract class RepositoryLockingPlugin
@Inject
constructor(
  private val flow: FlowScope,
  private val results: FlowProviders,
  private val objects: ObjectFactory,
) : Plugin<PluginAware> {
  // Settings' ObjectFactory cannot inject these build-scoped services. Get them from the plugin
  // instead.
  @get:Inject internal abstract val selectors: VersionSelectorScheme
  @get:Inject internal abstract val resources: FileResourceRepository
  @get:Inject internal abstract val localMaven: LocalMavenRepositoryLocator

  override fun apply(target: PluginAware) {
    when (target) {
      is Settings -> install(target)
      is Project -> install(target)
      else -> throw GradleException("Apply repository locking in settings or a project.")
    }
  }

  private fun install(settings: Settings) {
    val gradle = settings.gradle
    val options =
      settings.extensions.create("repositoryLocking", RepositoryLockingExtension::class.java)

    val root = settings.layout.rootDirectory

    val lock =
      configureLocking(
        gradle = gradle,
        directory = root,
        root = root.asFile,
        path = ":",
        options = options,
        // The root project does not exist yet when Gradle applies a settings plugin.
        buildDirectory =
          gradle.providers.provider { gradle.rootProject.layout.buildDirectory.get() },
      )

    val bindings =
      objects.newInstance(
        RepositoryBindings::class.java,
        lock,
        gradle,
        settings.settingsDir,
        localMaven,
      )

    val plugins = settings.pluginManagement.repositories
    val scriptRepositories = settings.buildscript.repositories
    val classpath =
      settings.buildscript.configurations.getByName(ScriptHandler.CLASSPATH_CONFIGURATION)

    // Gradle copies explicit plugin repositories but adds the implicit Portal directly.
    val settingsPluginsResolved =
      scriptRepositories.any { it.isPluginCopy() } || classpath.dependencies.isNotEmpty()

    fun scriptScope(id: String): String =
      if (plugins.isEmpty() && id == "gradlePluginPortal") {
        "pluginManagement"
      } else {
        "settings.buildscript"
      }

    if (!settingsPluginsResolved) {
      // The early settings script runs before Gradle resolves plugin markers.
      bindings.watch("pluginManagement", plugins)
    } else if (gradle.flag("regenerateLocks")) {
      bindings.recordSettingsClasspath(settings, classpath, ::scriptScope)
    }

    // Gradle looks up plugin markers in detached configurations before resolving the script
    // classpath.
    settings.pluginManagement.resolutionStrategy.eachPlugin { bindings.checkEndpoints() }

    // A script applied in pluginManagement runs before Gradle resolves the settings classpath.
    scriptRepositories.whenObjectAdded { repository ->
      bindings.configure(scriptRepositories, repository, ::scriptScope)
    }

    bindings.checkBeforeResolution(settings.buildscript.configurations)

    gradle.settingsEvaluated {
      lock.mode.finalizeValue()
      if (settingsPluginsResolved) {
        bindings.watch("pluginManagement", plugins)
      }

      bindings.watch(
        "dependencyResolutionManagement",
        settings.dependencyResolutionManagement.repositories,
      )
      bindings.checkEndpoints()

      // Make Gradle's implicit plugin portal visible to the filters before project plugins resolve.
      if (plugins.isEmpty()) {
        plugins.gradlePluginPortal()
      }
    }
    gradle.lifecycle.beforeProject { lock.watchProject(it) }
  }

  private fun install(project: Project) {
    if (project.extensions.extraProperties.has(COVERED_BY_SETTINGS)) {
      return
    }

    val options =
      project.extensions.create("repositoryLocking", RepositoryLockingExtension::class.java)

    val lock =
      configureLocking(
        gradle = project.gradle,
        directory = project.layout.projectDirectory,
        root = project.rootDir,
        path = project.path,
        options = options,
        buildDirectory = project.layout.buildDirectory,
      )

    lock.watchProject(project, fromSettings = false)
  }

  private fun configureLocking(
    gradle: Gradle,
    directory: Directory,
    root: File,
    path: String,
    options: RepositoryLockingExtension,
    buildDirectory: Provider<Directory>,
  ): RepositoryLock {
    val warning = checkGradleVersion(GradleVersion.current(), gradle.flag(SUPPRESS_VERSION_WARNING))
    if (warning != null) {
      Logging.getLogger(RepositoryLockingPlugin::class.java).warn(warning)
    }

    options.requireContentFilters.convention(false).finalizeValueOnRead()
    options.clearContentFiltersOnRegeneration.convention(false).finalizeValueOnRead()
    val lockfile = directory.file(LOCK)
    val mode = objects.property(RepositoryMode::class.java)

    if (!gradle.flag("regenerateLocks")) {
      val contents =
        gradle.providers.of(LockfileContents::class.java) {
          it.parameters.lockfile.set(lockfile)
        }

      // Only query the value source when the lockfile is a configuration cache input.
      mode.set(
        options.requireContentFilters.map { required ->
          if (required) {
            RepositoryMode.RequireContentFilters
          } else {
            val text =
              contents.orNull
                ?: throw GradleException(
                  "Missing ${lockfile.asFile}. Run your tasks with -PregenerateLocks to create it.",
                )
            RepositoryMode.Locked(readLock(text))
          }
        },
      )
      mode.finalizeValueOnRead()
      return RepositoryLock(root, mode)
    }

    val startParameter = gradle.startParameter
    if (startParameter.isDryRun || startParameter.isTaskGraph) {
      val option = if (startParameter.isDryRun) "--dry-run" else "--task-graph"
      throw GradleException(
        "Cannot use $option with -PregenerateLocks. " +
          "Skipping tasks can leave dependencies out of the lockfile. Rerun without $option.",
      )
    }

    val dsl =
      if (gradle.flag("groovyRepositoryFilters")) {
        RepositoryDsl.GROOVY
      } else {
        RepositoryDsl.KOTLIN
      }

    val service = gradle.recordingService(path)
    val recorder =
      objects.newInstance(
        Recorder::class.java,
        gradle,
        selectors,
        resources,
        options.clearContentFiltersOnRegeneration,
      )
    service.get().attach(recorder)

    flow.always(FinishRecording::class.java) { spec ->
      val parameters = spec.parameters
      parameters.recording.set(service)
      parameters.success.set(results.buildWorkResult.map { it.failure.isEmpty })
      parameters.lockfile.set(lockfile.asFile)
      parameters.reports.set(buildDirectory.map { it.dir(REPORTS).asFile })
      parameters.dsl.set(dsl)
      parameters.excludedPrefixes.set(options.additionalExcludedSingleSegmentGroupPrefixes)
      parameters.keepRepositories.set(
        options.keepRepositories.map { entries -> entries.map { it.repositoryId(root) } },
      )
      parameters.keepAllRepositories.set(options.clearContentFiltersOnRegeneration)
    }

    return RepositoryLock(root, mode.value(RepositoryMode.Record(path)))
  }

  private companion object {
    const val LOCK = "gradle/repositories.lock"
    const val REPORTS = "reports/repository-locking"
  }
}

/** Supplies the lockfile text as a configuration cache input. */
internal abstract class LockfileContents : ValueSource<String, LockfileContents.Parameters> {
  interface Parameters : ValueSourceParameters {
    val lockfile: RegularFileProperty
  }

  // Gradle can reuse a file fingerprint if the size and modification time stay the same.
  override fun obtain(): String? =
    try {
      Files.readString(parameters.lockfile.get().asFile.toPath())
    } catch (_: NoSuchFileException) {
      null
    }
}

// Compare the base version so previews and patches use the same release boundaries.
internal fun checkGradleVersion(version: GradleVersion, suppressWarning: Boolean): String? {
  val base = version.baseVersion
  if (base < GradleVersion.version("9.7.0")) {
    throw GradleException("Repository locking requires Gradle 9.7 or newer. Found $version.")
  }
  if (base < GradleVersion.version("9.10.0") || suppressWarning) {
    return null
  }
  return "Repository locking has been tested through Gradle 9.9. You're running $version. " +
    "Set $SUPPRESS_VERSION_WARNING=true in gradle.properties to hide this warning."
}

internal fun Gradle.flag(name: String): Boolean =
  when (providers.gradleProperty(name).orNull) {
    null,
    "false" -> false
    // Gradle supplies an empty string for a bare -P flag.
    "",
    "true" -> true
    else -> throw GradleException("Use -P$name without a value, or set it to true or false.")
  }

// Gradle isolates beforeProject actions. Each project looks up the recorder by its owner's path.
private fun Gradle.recordingService(path: String) =
  sharedServices.registerIfAbsent("repositoryLocking$path", Recording::class.java) {}

/** Each build or standalone project uses one mode for all its repository handlers. */
private sealed interface RepositoryMode {
  class Record(val path: String) : RepositoryMode

  class Locked(val rules: Locks) : RepositoryMode

  data object RequireContentFilters : RepositoryMode
}

private class RepositoryLock(val root: File, val mode: Property<RepositoryMode>) {
  fun watchProject(project: Project, fromSettings: Boolean = true) {
    val bindings =
      project.objects.newInstance(
        RepositoryBindings::class.java,
        this,
        project.gradle,
        project.projectDir,
      )

    if (fromSettings) {
      // Isolated projects cannot read Gradle.extensions to detect the settings plugin.
      project.extensions.extraProperties.set(COVERED_BY_SETTINGS, true)
      val script = "buildscript:${project.path}"
      bindings.watch(script, project.buildscript.repositories)
      bindings.checkBeforeResolution(project.buildscript.configurations)
    }

    bindings.watch("project:${project.path}", project.repositories)
    bindings.checkBeforeResolution(project.configurations)
    project.afterEvaluate {
      if (!fromSettings) {
        mode.finalizeValue()
      }
      bindings.checkEndpoints()
    }
  }
}

/** Tracks repository declarations for one settings or project script. */
private abstract class RepositoryBindings
@Inject
constructor(
  private val lock: RepositoryLock,
  gradle: Gradle,
  private val baseDir: File,
  private val localMaven: LocalMavenRepositoryLocator,
) {
  private val recorder by lazy {
    val recording = lock.mode.get() as? RepositoryMode.Record
    recording?.let { gradle.recordingService(it.path).get().recorder }
  }

  private val endpoints = mutableMapOf<MavenArtifactRepository, RepositoryDeclaration>()
  private val recordedHandlers = mutableMapOf<String, RepositoryHandler>()

  fun recordSettingsClasspath(
    settings: Settings,
    classpath: Configuration,
    scriptScope: (String) -> String,
  ) {
    // Reading the result after Gradle resets the classpath would resolve it a second time.
    if (
      !System.getProperty(KEEP_CLASSPATH).toBoolean() ||
        classpath.state != Configuration.State.RESOLVED
    ) {
      throw GradleException(
        "Enable classpath retention before Gradle resolves the settings plugins. " +
          "Rerun your tasks with -PregenerateLocks -D$KEEP_CLASSPATH=true.",
      )
    }

    val repositories = buildList {
      for (repository in settings.buildscript.repositories) {
        if (!repository.isPluginCopy()) {
          add(declaration(repository, scriptScope))
        }
      }
      for (repository in settings.pluginManagement.repositories) {
        add(declaration(repository) { "pluginManagement" })
      }
    }

    val root = classpath.incoming.resolutionResult.rootComponent.get()
    checkNotNull(recorder).recordSettingsClasspath(repositories, root)
  }

  private fun declaration(
    repository: ArtifactRepository,
    scopeFor: (String) -> String,
  ): RepositoryDeclaration {
    val id = repository.repositoryId(lock.root, baseDir, localMaven)
    return RepositoryDeclaration(scopeFor(id), id, repository as MavenArtifactRepository)
  }

  fun watch(scope: String, repositories: RepositoryHandler) {
    repositories.configureEach { repository -> configure(repositories, repository) { scope } }
  }

  fun configure(
    handler: RepositoryHandler,
    repository: ArtifactRepository,
    scopeFor: (String) -> String,
  ) {
    // Gradle copies the filters before eachPlugin runs. The copy handles plugin marker requests.
    if (repository.isPluginCopy()) {
      recorder?.clearContentFilters(repository)
      return
    }

    val entry = declaration(repository, scopeFor)
    val scope = entry.scope
    endpoints[entry.repository] = entry

    when (val mode = lock.mode.get()) {
      is RepositoryMode.Locked -> repository.enforce(mode.rules[scope]?.get(entry.id).orEmpty())
      RepositoryMode.RequireContentFilters -> repository.requireContentFilter()
      is RepositoryMode.Record -> {
        recordedHandlers[scope] = handler
        recorder?.declare(scope, handler.declarations(scope))
      }
    }
  }

  private fun RepositoryHandler.declarations(scope: String): List<RepositoryDeclaration> =
    mapNotNull { repository ->
      endpoints[repository]?.takeIf { it.scope == scope }?.current()
    }

  fun checkBeforeResolution(configurations: ConfigurationContainer) {
    // A plugin can resolve dependencies before evaluation ends or change a URL afterwards.
    configurations.configureEach { configuration ->
      // With a regular plugins block, Gradle has already resolved the script classpath.
      if (configuration.state == Configuration.State.UNRESOLVED) {
        configuration.incoming.beforeResolve { checkEndpoints() }
      }
    }
  }

  fun checkEndpoints() {
    endpoints.values.forEach(RepositoryDeclaration::checkEndpoint)

    // Build logic can remove or reorder repositories after the declaration callbacks run.
    for ((scope, handler) in recordedHandlers) {
      recorder?.prepareForResolution(scope, handler.declarations(scope))
    }
  }
}
