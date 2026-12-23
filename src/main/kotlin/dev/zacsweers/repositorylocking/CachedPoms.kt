package dev.zacsweers.repositorylocking

import java.io.File
import java.net.URI
import javax.inject.Inject
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.component.ModuleComponentSelector
import org.gradle.api.artifacts.repositories.MavenArtifactRepository
import org.gradle.api.internal.artifacts.ImmutableModuleIdentifierFactory
import org.gradle.api.internal.artifacts.ivyservice.ivyresolve.parser.DescriptorParseContext
import org.gradle.api.internal.artifacts.ivyservice.ivyresolve.parser.GradlePomModuleDescriptorParser
import org.gradle.api.internal.artifacts.ivyservice.ivyresolve.strategy.VersionSelector
import org.gradle.api.internal.artifacts.ivyservice.ivyresolve.strategy.VersionSelectorScheme
import org.gradle.api.internal.artifacts.ivyservice.modulecache.FileStoreAndIndexProvider
import org.gradle.api.internal.artifacts.repositories.descriptor.MavenRepositoryDescriptor
import org.gradle.api.internal.artifacts.repositories.metadata.MavenMutableModuleMetadataFactory
import org.gradle.api.internal.artifacts.repositories.metadata.MetadataFileSource
import org.gradle.api.internal.artifacts.repositories.resolver.MavenUniqueSnapshotComponentIdentifier
import org.gradle.api.internal.component.ArtifactType
import org.gradle.internal.component.external.model.DefaultModuleComponentIdentifier
import org.gradle.internal.hash.ChecksumService
import org.gradle.internal.resource.local.FileResourceRepository
import org.gradle.internal.resource.local.LocallyAvailableExternalResource

internal fun missingMetadata(
  id: ModuleComponentIdentifier,
  referencedBy: ModuleComponentIdentifier? = null,
): Nothing {
  // A cached descriptor can reference a POM from a mirror the build no longer declares.
  val reference = referencedBy?.let { " referenced by $it" }.orEmpty()
  error(
    "Gradle's cache does not identify a declared repository for $id$reference. " +
      "Rerun the same tasks online with -PregenerateLocks --refresh-dependencies.",
  )
}

/** Reads parent POMs and imported BOMs from local repositories and Gradle's cache. */
internal abstract class CachedPoms
@Inject
constructor(
  selectors: VersionSelectorScheme,
  private val resources: FileResourceRepository,
  private val checksums: ChecksumService,
  stores: FileStoreAndIndexProvider,
  identifiers: ImmutableModuleIdentifierFactory,
  metadata: MavenMutableModuleMetadataFactory,
) {
  private val index = stores.externalResourceIndex
  private val parser = GradlePomModuleDescriptorParser(selectors, identifiers, resources, metadata)

  /** Returns the local POM for [id] at [repository] without making a network request. */
  fun lookup(repository: MavenArtifactRepository, id: ModuleComponentIdentifier): File? {
    val base = (repository.asResolutionAwareRepository.descriptor as MavenRepositoryDescriptor).url

    // Unique snapshots keep the SNAPSHOT directory and use a timestamp only in the filename.
    val snapshot = id as? MavenUniqueSnapshotComponentIdentifier
    val directory = snapshot?.snapshotVersion ?: id.version
    val version = snapshot?.timestampedVersion ?: id.version

    val group = id.group.replace('.', '/')
    val path = "${base.path.trimEnd('/')}/$group/${id.module}/$directory/${id.module}-$version.pom"
    val uri = URI(base.scheme, base.authority, path, null, null).normalize()

    val file =
      if (uri.scheme == "file") {
        File(uri)
      } else {
        index.lookup(uri.toASCIIString())?.cachedFile
      }

    return file?.takeIf(File::isFile)
  }

  fun matches(
    repository: MavenArtifactRepository,
    id: ModuleComponentIdentifier,
    source: MetadataFileSource,
  ): Boolean {
    val file = lookup(repository, id) ?: return false
    // The descriptor retains the digest even if the POM has moved.
    return checksums.sha1(file) == source.sha1
  }

  /** Parses the POM for [id] using [resolve] to locate parents and imported BOMs. */
  fun parse(
    repository: MavenArtifactRepository,
    id: ModuleComponentIdentifier,
    redirected: Boolean,
    resolve: (ModuleComponentIdentifier) -> File,
  ) {
    val sources = repository.metadataSources

    // Explicit gradleMetadata() makes Gradle try the .module directly, before any POM.
    val skipPom = sources.isGradleMetadataEnabled || !sources.isMavenPomEnabled
    if (redirected && (skipPom || sources.isIgnoreGradleMetadataRedirectionEnabled)) {
      return
    }

    val pom = lookup(repository, id) ?: missingMetadata(id)
    val context =
      object : DescriptorParseContext {
        override fun getMetaDataArtifact(
          component: ModuleComponentIdentifier,
          type: ArtifactType,
        ): LocallyAvailableExternalResource = resources.resource(resolve(component))

        override fun getMetaDataArtifact(
          selector: ModuleComponentSelector,
          version: VersionSelector,
          type: ArtifactType,
        ): LocallyAvailableExternalResource {
          check(!version.isDynamic && '*' !in selector.version) {
            "Cannot lock dynamic version $selector referenced by the POM for $id. Use a fixed version."
          }

          // Gradle normalizes a single-version range such as [1.0] to its exact version.
          val component =
            DefaultModuleComponentIdentifier.newId(selector.moduleIdentifier, version.selector)
          return getMetaDataArtifact(component, type)
        }
      }

    // Gradle's parser handles inherited properties and nested imports.
    parser.parseMetaData(context, pom)
  }
}
