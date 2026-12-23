package dev.zacsweers.repositorylocking

import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import org.gradle.api.GradleException
import org.gradle.api.artifacts.repositories.ArtifactRepository
import org.gradle.api.artifacts.repositories.MavenArtifactRepository
import org.gradle.api.artifacts.result.ResolvedComponentResult
import org.gradle.api.configuration.BuildFeatures
import org.gradle.api.execution.TaskExecutionGraph
import org.gradle.api.internal.GradleInternal
import org.gradle.api.internal.artifacts.configurations.ResolveConfigurationDependenciesBuildOperationType.Details
import org.gradle.api.internal.artifacts.configurations.ResolveConfigurationDependenciesBuildOperationType.Repository
import org.gradle.api.internal.artifacts.configurations.ResolveConfigurationDependenciesBuildOperationType.Result
import org.gradle.api.internal.artifacts.ivyservice.ivyresolve.strategy.VersionSelectorScheme
import org.gradle.api.internal.artifacts.ivyservice.modulecache.ModuleRepositoryCacheProvider
import org.gradle.api.invocation.Gradle
import org.gradle.api.model.ObjectFactory
import org.gradle.api.provider.Provider
import org.gradle.internal.build.BuildModelLifecycleListener
import org.gradle.internal.build.BuildStateRegistry
import org.gradle.internal.configuration.problems.ProblemsListener
import org.gradle.internal.configuration.problems.PropertyTrace
import org.gradle.internal.event.ListenerManager
import org.gradle.internal.operations.BuildOperationDescriptor
import org.gradle.internal.operations.BuildOperationListener
import org.gradle.internal.operations.BuildOperationListenerManager
import org.gradle.internal.operations.OperationFinishEvent
import org.gradle.internal.operations.OperationIdentifier
import org.gradle.internal.operations.OperationProgressEvent
import org.gradle.internal.operations.OperationStartEvent
import org.gradle.internal.resource.local.FileResourceRepository

private const val ALLOW_MAVEN_LOCAL = "allowMavenLocalForLocking"
private const val RECORDING_FAILED = "dev.zacsweers.repository-locking.recordingFailed"

/**
 * Observes completed graphs, including detached configurations Gradle creates to resolve plugins.
 */
internal abstract class Recorder
@Inject
constructor(
  gradle: Gradle,
  private val selectors: VersionSelectorScheme,
  resources: FileResourceRepository,
  private val clearFilters: Provider<Boolean>,
  objects: ObjectFactory,
  builds: BuildStateRegistry,
  private val listeners: BuildOperationListenerManager,
  features: BuildFeatures,
) : BuildOperationListener, AutoCloseable {
  @get:Inject protected abstract val caches: ModuleRepositoryCacheProvider
  @get:Inject protected abstract val problems: ProblemsListener

  private val buildPath = gradle.buildPath
  private val buildServices = (gradle as GradleInternal).services
  private val rootProperties = builds.rootBuild.mutableModel.extensions.extraProperties
  private val allowMavenLocal = gradle.flag(ALLOW_MAVEN_LOCAL)
  private val poms = objects.newInstance(CachedPoms::class.java, selectors, resources)

  // Each handler owns the order of its repositories and replaces its own list.
  private val declarations = ConcurrentHashMap<String, List<RepositoryDeclaration>>()

  // Callbacks only add results. The finish action orders the distinct results after build work.
  private val findings = ConcurrentHashMap.newKeySet<ResolutionFinding>()

  init {
    checkTaskGraph(features.configurationCache.active.get())
  }

  // Register only after the build service has taken responsibility for removing the listener.
  fun start() {
    listeners.addListener(this)
  }

  override fun close() {
    listeners.removeListener(this)
  }

  private fun checkTaskGraph(cacheActive: Boolean) {
    // A project-scoped task graph cannot inspect other projects' tasks under Isolated Projects.
    val graph = buildServices.get(TaskExecutionGraph::class.java)

    graph.whenReady {
      // Excluding every task must leave the existing lockfile intact.
      if (it.allTasks.isEmpty()) {
        throw GradleException(
          "No tasks selected. Run -PregenerateLocks with the tasks you want to record.",
        )
      }

      // Gradle resolves some tools, including Android's AAPT2, only when serializing tasks.
      // Discard the entry after serialization so the original graph keeps this recorder alive.
      if (cacheActive) {
        problems.forIncompatibleTask(
          PropertyTrace.BuildLogicClass(RepositoryLockingPlugin::class.java.name),
          "Regenerating repository locks with -PregenerateLocks requires fresh dependency resolution",
        )
      }
    }
  }

  /** Replaces the repositories for [scope] in search order. */
  fun declare(scope: String, repositories: List<RepositoryDeclaration>) {
    // Detached configurations can resolve as soon as the repository is added.
    if (!allowMavenLocal && repositories.any { it.repository.isMavenLocal }) {
      throw GradleException(
        "Cannot regenerate repository locks with mavenLocal() in ${location(scope)}. " +
          "Gradle may select dependencies installed only on this machine. " +
          "The generated filters and lockfile can break builds on other machines. " +
          "Disable mavenLocal() or rerun with -P$ALLOW_MAVEN_LOCAL to allow it.",
      )
    }

    declarations[scope] = repositories
  }

  private fun location(scope: String): String {
    val handler =
      when {
        scope.startsWith("project:") -> "repositories for project '${scope.substringAfter(':')}'"
        scope.startsWith("buildscript:") ->
          "buildscript.repositories for project '${scope.substringAfter(':')}'"
        else -> "$scope.repositories"
      }

    return "$handler (build '$buildPath')"
  }

  private fun checkRepositoryOrder(scope: String, repositories: List<RepositoryDeclaration>) {
    val portal = repositories.indexOfFirst { it.id == "gradlePluginPortal" }
    val central = repositories.indexOfFirst { it.id == "mavenCentral" }

    if (portal >= 0 && portal < central) {
      throw GradleException(
        "Declare mavenCentral() before gradlePluginPortal() in ${location(scope)}. " +
          "Gradle reports the Plugin Portal as the source even when it redirects a request to " +
          "Maven Central.",
      )
    }
  }

  fun prepareForResolution(scope: String, repositories: List<RepositoryDeclaration>) {
    checkRepositoryOrder(scope, repositories)

    // Gradle applies exclusiveContent to the whole handler after it adds the repository.
    repositories.forEach { clearContentFilters(it.repository) }
    declare(scope, repositories)
  }

  /** Records the classpath resolved before this listener started, with its original filters. */
  fun recordSettingsClasspath(
    repositories: List<RepositoryDeclaration>,
    root: ResolvedComponentResult,
  ) {
    for ((scope, entries) in repositories.groupBy { it.scope }) {
      checkRepositoryOrder(scope, entries)
      declare(scope, entries)
    }

    record(repositories, root)
  }

  private fun record(repositories: List<RepositoryDeclaration>, root: ResolvedComponentResult) {
    val graph = ResolutionGraph(repositories, selectors, caches, poms)
    findings.addAll(graph.record(root))
  }

  /** Stops recording and returns the validated mappings in repository search order. */
  fun finish(): RecordedRepositories {
    // Callbacks run inline, so build work has finished publishing results by the time this runs.
    close()

    val observations = mutableListOf<Observation>()
    val dynamicRequests = mutableListOf<String>()
    val failures = mutableListOf<GradleException>()

    for (finding in findings) {
      when (finding) {
        is Observation -> observations.add(finding)
        is DynamicRequest -> dynamicRequests.add(finding.description)
        is RecordingFailure -> failures.add(finding.cause)
      }
    }

    // Other callbacks may already be running when the first failure detaches the listener.
    if (failures.isNotEmpty()) {
      failures.sortBy { it.message }
      val first = failures.first()
      failures.drop(1).forEach(first::addSuppressed)
      throw first
    }

    if (dynamicRequests.isNotEmpty()) {
      throw GradleException(
        "Cannot regenerate repository locks for build '$buildPath' with dynamic version selectors:\n" +
          dynamicRequests.sorted().joinToString("\n") { "  $it" } +
          "\nUse fixed versions and rerun with -PregenerateLocks.",
      )
    }

    // Parallel builds can finish resolutions in any order. Preserve repository declaration order.
    val order = declarations.mapValues { (_, repositories) -> repositories.map { it.id } }
    val byRepository =
      compareBy(
        Observation::scope,
        { order.getValue(it.scope).indexOf(it.repository) },
        // Repositories removed after resolution all have position -1.
        Observation::repository,
        { it.module.group },
        { it.module.name },
      )

    // Even unused buildscript repositories affect which filters Gradle accepts.
    return RecordedRepositories(observations.sortedWith(byRepository).toSet(), order)
  }

  // Gradle computes buildFailed before the root's finish actions validate their recordings.
  // The root Gradle instance is shared even when each build loads the plugin separately.
  fun markRecordingFailed() {
    rootProperties.set(RECORDING_FAILED, true)
  }

  // Included builds finish before Gradle reports root settings and task failures.
  fun onBuildTreeSuccess(write: () -> Unit) {
    val lifecycle = buildServices.get(ListenerManager::class.java)
    lifecycle.addListener(
      object : BuildModelLifecycleListener {
        override fun beforeModelDiscarded(model: GradleInternal, buildFailed: Boolean) {
          if (!buildFailed && !rootProperties.has(RECORDING_FAILED)) {
            write()
          }
        }
      },
    )
  }

  /** Only the regeneration listener may remove a build's own filters. */
  fun clearContentFilters(repository: ArtifactRepository) {
    if (clearFilters.get()) {
      repository.clearContentFilters()
    }
  }

  override fun started(buildOperation: BuildOperationDescriptor, startEvent: OperationStartEvent) {
    val details = buildOperation.details as? Details ?: return
    if (details.buildPath != buildPath || declarations.isEmpty()) {
      return
    }

    // A detached configuration can resolve before project evaluation finishes. Only change
    // repositories whose Gradle descriptor belongs to this build.
    val declared = repositoriesFor(details)
    for (repository in details.repositories.orEmpty()) {
      val source = declared.match(repository, identityOnly = true) ?: continue
      clearContentFilters(source.repository)
    }
  }

  override fun progress(
    operationIdentifier: OperationIdentifier,
    progressEvent: OperationProgressEvent,
  ) = Unit

  override fun finished(
    buildOperation: BuildOperationDescriptor,
    finishEvent: OperationFinishEvent,
  ) {
    val details = buildOperation.details as? Details ?: return

    // Gradle 9.7 reports detached plugin lookups from included builds under the root path.
    // Only the original descriptor can distinguish two builds using the same plugin repository.
    val unscopedScript =
      details.buildPath == ":" && details.projectPath == null && details.isScriptConfiguration
    if (!unscopedScript && details.buildPath != buildPath) {
      return
    }

    val result = finishEvent.result as? Result ?: return

    try {
      val declared = repositoriesFor(details)
      val repositories =
        details.repositories
          .orEmpty()
          .mapNotNull { declared.match(it, identityOnly = unscopedScript) }
          .distinct()

      if (repositories.isNotEmpty()) {
        record(repositories, result.rootComponent)
      }
    } catch (e: Exception) {
      val message =
        "Cannot record repositories for ${buildOperation.displayName} in build '$buildPath'. ${e.message}"

      // No later resolution can repair a partial recording. Report the cause from the flow action.
      findings.add(RecordingFailure(GradleException(message, e)))
      close()
    }
  }

  private fun repositoriesFor(details: Details): List<RepositoryDeclaration> {
    val project = details.projectPath
    if (project == null) {
      // Gradle 9.8+ reports pathless settings resolutions, including catalogs, as scripts.
      return SETTINGS_SCOPES.flatMap(::currentRepositories)
    }

    return if (details.isScriptConfiguration) {
      currentRepositories("pluginManagement") + currentRepositories("buildscript:$project")
    } else {
      // Detached configurations bypass the project's beforeResolve hooks.
      currentRepositories("dependencyResolutionManagement") +
        currentRepositories("project:$project")
    }
  }

  private fun currentRepositories(scope: String): List<RepositoryDeclaration> =
    declarations[scope].orEmpty().map { it.current() }

  private fun List<RepositoryDeclaration>.match(
    repository: Repository,
    identityOnly: Boolean,
  ): RepositoryDeclaration? {
    // Gradle passes the descriptor's properties by reference when reporting an operation.
    val properties = repository.properties
    val original = firstOrNull { it.properties === properties }
    if (original != null) {
      return original
    }

    // A project buildscript can also have no project path. Check only the published identities
    // here, since another project may still be configuring its repositories.
    val published =
      declarations.values.firstNotNullOfOrNull { scope ->
        scope.firstOrNull { it.properties === properties }
      }
    if (published != null || identityOnly) {
      return published
    }

    // A copied descriptor can only identify a repository in a known scope.
    val copies = filter {
      it.name == repository.name && it.type == repository.type && it.properties == properties
    }

    check(copies.size <= 1) {
      "Ambiguous repository ${repository.name} in ${copies.map(RepositoryDeclaration::scope)}"
    }

    return copies.singleOrNull()
  }
}

private class RecordingFailure(val cause: GradleException) : ResolutionFinding

/** A repository and the descriptor values used to identify it in resolution events. */
internal class RepositoryDeclaration(
  val scope: String,
  val id: String,
  val repository: MavenArtifactRepository,
) {
  private val url = repository.url
  val name = repository.name
  private val descriptor = repository.asResolutionAwareRepository.descriptor
  val type = descriptor.type.name
  val properties = descriptor.properties

  // Only create a resolver for a repository used in an observed graph.
  val resolver by lazy { repository.asResolutionAwareRepository.createResolver() }

  fun checkEndpoint() {
    if (repository.url != url) {
      throw GradleException(
        "Repository '$name' changed URL after it was added. Set its final URL inside maven { ... }.",
      )
    }
    repository.checkArtifactUrls()
  }

  fun current(): RepositoryDeclaration {
    // Changing metadata sources replaces the descriptor while keeping the same repository ID.
    if (descriptor === repository.asResolutionAwareRepository.descriptor) {
      return this
    }

    checkEndpoint()
    return RepositoryDeclaration(scope, id, repository)
  }

  val pomEnabled: Boolean
    get() = repository.metadataSources.isMavenPomEnabled
}

/** One build's repository mappings and the repository IDs in each scope's search order. */
internal class RecordedRepositories(
  val observations: Set<Observation>,
  val declarations: Map<String, List<String>>,
)
