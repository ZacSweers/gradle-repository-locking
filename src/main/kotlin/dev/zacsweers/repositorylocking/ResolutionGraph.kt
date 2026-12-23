package dev.zacsweers.repositorylocking

import java.io.File
import java.nio.file.Files
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.component.ModuleComponentSelector
import org.gradle.api.artifacts.result.DependencyResult
import org.gradle.api.artifacts.result.ResolvedComponentResult
import org.gradle.api.artifacts.result.ResolvedDependencyResult
import org.gradle.api.internal.artifacts.ivyservice.ivyresolve.strategy.VersionSelectorScheme
import org.gradle.api.internal.artifacts.ivyservice.modulecache.ModuleRepositoryCacheProvider
import org.gradle.api.internal.artifacts.repositories.ArtifactRepositoryInternal
import org.gradle.api.internal.artifacts.repositories.ArtifactResolutionDetails
import org.gradle.api.internal.artifacts.repositories.metadata.MetadataFileSource
import org.gradle.api.internal.artifacts.repositories.resolver.MavenUniqueSnapshotComponentIdentifier
import org.gradle.api.internal.artifacts.result.ResolvedComponentResultInternal
import org.gradle.internal.component.external.model.DefaultModuleComponentIdentifier

/** Collects repository mappings and dynamic version requests for one resolved configuration. */
internal class ResolutionGraph(
  private val repositories: List<RepositoryDeclaration>,
  private val selectors: VersionSelectorScheme,
  private val caches: ModuleRepositoryCacheProvider,
  private val poms: CachedPoms,
) {
  private val findings = mutableSetOf<ResolutionFinding>()

  private val selected = mutableMapOf<ModuleComponentIdentifier, List<RepositoryDeclaration>>()
  private val visitedMetadata = mutableSetOf<ModuleComponentIdentifier>()

  fun record(root: ResolvedComponentResult): Set<ResolutionFinding> {
    val byName = repositories.groupBy(RepositoryDeclaration::name)
    val queue = ArrayDeque<ResolvedComponentResult>()
    val visited = mutableSetOf<ResolvedComponentResult>()

    queue.add(root)
    while (queue.isNotEmpty()) {
      val component = queue.removeFirst()
      if (!visited.add(component)) {
        continue
      }

      for (dependency in component.dependencies) {
        // A fixed version and a dynamic selector can resolve to the same component.
        checkRequest(dependency)
        if (dependency is ResolvedDependencyResult) {
          queue.add(dependency.selected)
        }
      }

      // Project components can lead to external modules even though they have no repository.
      val id = component.id as? ModuleComponentIdentifier ?: continue
      // Gradle's build operation reads this same ID from the selected component.
      val name = (component as ResolvedComponentResultInternal).repositoryId
      selected[id] = byName[name].orEmpty()
    }

    // A BOM imported by a POM can also be a selected platform with a known repository.
    for (id in selected.keys) {
      recordMetadata(id)
    }

    return findings
  }

  private fun checkRequest(dependency: DependencyResult) {
    val requested = dependency.requested as? ModuleComponentSelector ?: return
    val constraint = requested.versionConstraint
    val versions =
      listOf(constraint.requiredVersion, constraint.strictVersion, constraint.preferredVersion)

    for (version in versions) {
      // Gradle's selector parser treats asterisks as literals.
      if (version.isNotEmpty() && ('*' in version || selectors.parseSelector(version).isDynamic)) {
        val coordinate = "${requested.group}:${requested.module}:$version"
        findings.add(DynamicRequest("$coordinate requested by ${dependency.from.id.displayName}"))
      }
    }
  }

  private fun observe(repository: RepositoryDeclaration, id: ModuleComponentIdentifier) {
    findings.add(Observation(repository.scope, repository.id, Module(id.group, id.module)))
  }

  private fun recordMetadata(
    id: ModuleComponentIdentifier,
    expected: MetadataFileSource? = null,
    referencedBy: ModuleComponentIdentifier? = null,
  ) {
    if (!visitedMetadata.add(id)) {
      return
    }

    // Parent POMs and imported BOMs may be absent from the resolved graph.
    val candidates = selected[id] ?: repositories
    val matches = candidates.mapNotNull { candidate ->
      // The current filter can exclude a cached parent even with a single repository.
      if ((expected != null || candidates.size > 1) && !candidate.accepts(id)) {
        return@mapNotNull null
      }

      candidate.matchingSources(id, expected)?.let { candidate to it }
    }

    val (origin, sources) = matches.firstOrNull() ?: missingMetadata(id, referencedBy)

    // Identical parent POMs can be cached at several endpoints. Gradle searches eligible
    // repositories in declaration order. A selected component must have a unique origin.
    if (expected == null) {
      val sameOrigin = matches.all { (repo, _) ->
        repo.id == origin.id && repo.resolver.id == origin.resolver.id
      }
      check(sameOrigin) {
        val ids = matches.map { (repo, _) -> repo.id }
        "Ambiguous repository for $id. Matched $ids. Give each repository a unique name."
      }
    }

    for ((repository, _) in matches) {
      if (repository.id == origin.id) {
        observe(repository, id)
      }
    }

    // Gradle 9.10 renamed the filename accessor on the artifact ID.
    val redirected = sources.any { it.artifactFile.extension == "module" }
    val missingSources = expected != null && sources.isEmpty()
    val hasPomReferences = expected == null && sources.size > 1

    // Redirects drop POM sources. Even when present, source IDs contain the selected versions.
    // Only the original POM shows whether the requested versions were dynamic.
    if (redirected || missingSources || hasPomReferences) {
      poms.parse(origin.repository, id, redirected) { parent ->
        // Use the exact file Gradle read. The source loop below records its repository.
        sources.cachedPom(parent) ?: findParentPom(parent, id)
      }
    }

    // Gradle can drop the timestamp from the component ID of a snapshot's own cached metadata.
    val snapshotVersion = (id as? MavenUniqueSnapshotComponentIdentifier)?.snapshotVersion
    for (source in sources) {
      val parent = source.artifactId.componentIdentifier
      val ownMetadata =
        parent.moduleIdentifier == id.moduleIdentifier &&
          (parent.version == id.version || parent.version == snapshotVersion)
      if (!ownMetadata && parent !in selected) {
        recordMetadata(parent, source, referencedBy = id)
      }
    }
  }

  /** Returns the first eligible parent POM. Fails if the cached copies differ. */
  private fun findParentPom(
    parent: ModuleComponentIdentifier,
    child: ModuleComponentIdentifier,
  ): File {
    val candidates = selected[parent] ?: repositories
    val available = candidates.mapNotNull { candidate ->
      if (!candidate.accepts(parent)) {
        return@mapNotNull null
      }

      // After a redirect, the parent's own descriptor still points to its timestamped POM.
      val metadata = candidate.sources(parent)
      // A repository with POM metadata disabled needs another metadata source for this module.
      if (metadata == null && !candidate.pomEnabled) {
        return@mapNotNull null
      }

      val file = metadata?.cachedPom(parent) ?: poms.lookup(candidate.repository, parent)
      file?.let { candidate to it }
    }

    val (owner, file) = available.firstOrNull() ?: missingMetadata(parent, child)
    val sameContent = available.all { (_, other) ->
      file == other || Files.mismatch(file.toPath(), other.toPath()) == -1L
    }
    check(sameContent) {
      "Different cached POMs for $parent referenced by $child. Regenerate with a fresh Gradle user home."
    }

    observe(owner, parent)
    return file
  }

  /**
   * Returns the cached sources or `null` if the repository does not match. A matching POM can have
   * an empty source list if Gradle has evicted its descriptor.
   */
  private fun RepositoryDeclaration.matchingSources(
    id: ModuleComponentIdentifier,
    expected: MetadataFileSource?,
  ): List<MetadataFileSource>? {
    val files = sources(id)
    if (expected == null) {
      return files
    }

    // A remote child's cached metadata can outlive the in-memory cache of its local parent.
    if (files == null && !pomEnabled) {
      return null
    }

    val exact =
      files.orEmpty().any {
        it.artifactId == expected.artifactId && it.sha1 == expected.sha1
      }
    if (!exact && !poms.matches(repository, id, expected)) {
      return null
    }

    return files.orEmpty()
  }

  private fun List<MetadataFileSource>.cachedPom(requested: ModuleComponentIdentifier): File? {
    // The POM parser requests the original version even for a timestamped snapshot.
    val source = firstOrNull { metadata ->
      val id = metadata.artifactId.componentIdentifier
      id.moduleIdentifier == requested.moduleIdentifier &&
        id.version == requested.version &&
        metadata.artifactFile.extension == "pom"
    }

    return source?.artifactFile?.takeIf(File::isFile)
  }

  private fun RepositoryDeclaration.accepts(id: ModuleComponentIdentifier): Boolean {
    val request =
      object : ArtifactResolutionDetails {
        var allowed = true

        override fun getModuleId() = id.moduleIdentifier

        override fun getComponentId() = id

        override fun isVersionListing() = false

        override fun notFound() {
          allowed = false
        }
      }

    val descriptor = (repository as ArtifactRepositoryInternal).repositoryDescriptorCopy
    descriptor.toContentFilter().execute(request)
    return request.allowed
  }

  private fun RepositoryDeclaration.sources(
    id: ModuleComponentIdentifier,
  ): List<MetadataFileSource>? {
    // Gradle persists remote metadata but keeps file repository metadata only for this build.
    val cache =
      if (resolver.isLocal) {
        caches.inMemoryOnlyCaches
      } else {
        caches.persistentCaches
      }

    // The resolver adds a timestamp to unique Maven snapshots after Gradle creates the cache key.
    val key =
      if (id is MavenUniqueSnapshotComponentIdentifier) {
        DefaultModuleComponentIdentifier.newId(id.moduleIdentifier, id.version)
      } else {
        id
      }

    val entry = cache.moduleMetadataCache.getCachedModuleDescriptor(resolver, key) ?: return null
    if (entry.isMissing) {
      return null
    }

    return buildList { entry.moduleSources.withSources(MetadataFileSource::class.java) { add(it) } }
  }
}
