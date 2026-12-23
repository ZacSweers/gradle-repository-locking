package dev.zacsweers.repositorylocking

import java.io.File
import java.net.URI
import org.gradle.api.GradleException
import org.gradle.api.artifacts.repositories.ArtifactRepository
import org.gradle.api.artifacts.repositories.MavenArtifactRepository
import org.gradle.api.internal.artifacts.mvnsettings.LocalMavenRepositoryLocator
import org.gradle.api.internal.artifacts.repositories.DefaultMavenLocalArtifactRepository
import org.gradle.api.internal.artifacts.repositories.ResolutionAwareRepository

/** Lockfile prefix for a `mavenLocal()` repository with a custom URL. */
internal const val CUSTOM_MAVEN_LOCAL = "mavenLocal:"

// A custom name or URL does not change the repository type.
internal val ArtifactRepository.isMavenLocal: Boolean
  get() = this is DefaultMavenLocalArtifactRepository

/** Returns a lockfile ID based on the repository type and URL. */
internal fun ArtifactRepository.repositoryId(
  root: File,
  baseDir: File,
  locator: LocalMavenRepositoryLocator,
): String {
  if (this !is MavenArtifactRepository) {
    throw GradleException(
      "Unsupported repository '$name'. Repository locking requires Maven repositories.",
    )
  }

  val uri = url.normalize()
  if (uri.rawUserInfo != null || uri.rawQuery != null || uri.rawFragment != null) {
    throw GradleException(
      "Remove credentials, queries and fragments from repository '$name' before locking.",
    )
  }

  checkArtifactUrls()

  if (isMavenLocal) {
    // Gradle uses Maven settings and resolves relative maven.repo.local paths from the project.
    val local = baseDir.resolve(locator.localMavenRepository).normalize()
    if (uri.scheme == "file" && File(uri) == local) {
      return "mavenLocal"
    }

    // The generated script needs mavenLocal() to preserve Gradle's local artifact validation.
    return CUSTOM_MAVEN_LOCAL + uri.portableUrl(root)
  }

  return uri.repositoryId(root)
}

/** Accept the same names and URLs in keepRepositories that Gradle uses for declarations. */
internal fun String.repositoryId(root: File): String =
  if (this in BUILT_IN_REPOSITORY_IDS) {
    this
  } else {
    URI.create(this).normalize().repositoryId(root)
  }

private fun URI.repositoryId(root: File): String =
  when (toASCIIString().trimEnd('/')) {
    "https://dl.google.com/dl/android/maven2",
    "https://maven.google.com" -> "google"
    "https://repo.maven.apache.org/maven2" -> "mavenCentral"
    "https://plugins.gradle.org/m2" -> "gradlePluginPortal"
    else -> portableUrl(root)
  }

/** Returns a checkout-relative file URL for repositories under [root]. */
private fun URI.portableUrl(root: File): String {
  val relative = root.toURI().relativize(this)
  val path = relative.toASCIIString().trimEnd('/')

  return if (relative.isAbsolute) {
    path
  } else {
    "file:./$path"
  }
}

// Only Gradle's internal interface exposes the effective descriptor and resolver factory.
internal val MavenArtifactRepository.asResolutionAwareRepository: ResolutionAwareRepository
  get() = this as ResolutionAwareRepository

/** Rejects repositories that can serve artifacts and metadata from different URLs. */
internal fun MavenArtifactRepository.checkArtifactUrls() {
  // The public artifactUrls getter emits a deprecation warning even for an empty list.
  val properties = asResolutionAwareRepository.descriptor.properties
  val extraUrls = properties["ARTIFACT_URLS"] as? Collection<*>
  if (!extraUrls.isNullOrEmpty()) {
    throw GradleException(
      "Repository '$name' has additional artifact URLs. Declare separate Maven repositories.",
    )
  }
}

// Gradle wraps plugin repositories when copying them to a script classpath.
internal fun ArtifactRepository.isPluginCopy(): Boolean =
  javaClass.name == "org.gradle.plugin.use.internal.PluginArtifactRepository"

/**
 * Requires at least one of the build's own includes to match before Gradle queries the repository.
 */
internal fun ArtifactRepository.requireContentFilter() {
  // Gradle allows every group until the first include. This one never matches.
  content { it.includeGroupByRegex("(?!)") }
}

/** Restricts this repository to [rules] and preserves the build's own content filters. */
internal fun ArtifactRepository.enforce(rules: List<Rule>) {
  content { filter ->
    if (rules.isEmpty()) {
      filter.excludeGroupByRegex(".*")
      return@content
    }

    val groupPatterns = mutableSetOf<String>()
    val modulesByGroup = mutableMapOf<String, MutableSet<String>>()

    for ((kind, group, module) in rules) {
      val groupPattern =
        when (kind) {
          Kind.PREFIX -> group.regexLiteral() + "(?:\\..*)?"
          Kind.GROUP,
          Kind.MODULE -> group.regexLiteral()
          Kind.GROUP_REGEX,
          Kind.MODULE_REGEX -> group
        }
      groupPatterns.add(groupPattern)

      if (module == null) {
        continue
      }

      val modulePattern =
        if (kind == Kind.MODULE) {
          module.regexLiteral()
        } else {
          module
        }
      modulesByGroup.getOrPut(groupPattern, ::mutableSetOf).add(modulePattern)
    }

    // Gradle combines includes by union. Exclusions also restrict includes added later.
    filter.excludeGroupByRegex(complement(groupPatterns))
    for ((groupPattern, modulePatterns) in modulesByGroup) {
      filter.excludeModuleByRegex(groupPattern, complement(modulePatterns))
    }
  }
}

// The end anchor keeps an allowed prefix like "androidx" from also matching "androidxtra".
private fun complement(patterns: Set<String>): String =
  patterns.joinToString("|", "(?!(?:", ")\\z).*")
