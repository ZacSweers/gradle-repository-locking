package dev.zacsweers.repositorylocking

import org.gradle.api.GradleException
import org.gradle.api.artifacts.repositories.ArtifactRepository
import org.gradle.api.artifacts.repositories.RepositoryContentDescriptor

// Gradle stores content and exclusiveContent rules in the same two sets. Only look up the
// internal fields when a build opts in to clearing them during regeneration.
private val filters by lazy { ContentFilters() }

internal fun ArtifactRepository.clearContentFilters() {
  try {
    content { filters.clear(it) }
  } catch (e: Exception) {
    throw GradleException(
      "Cannot clear content filters on repository '$name'. " +
        "Disable clearContentFiltersOnRegeneration and restore the original repositories " +
        "before running -PregenerateLocks again.",
      e,
    )
  }
}

private class ContentFilters {
  private val descriptor =
    Class.forName(
      "org.gradle.api.internal.artifacts.repositories.DefaultRepositoryContentDescriptor",
    )

  private val includes = descriptor.getDeclaredField("includeSpecs").apply { isAccessible = true }
  private val excludes = descriptor.getDeclaredField("excludeSpecs").apply { isAccessible = true }
  private val locked = descriptor.getDeclaredField("locked").apply { isAccessible = true }

  fun clear(content: RepositoryContentDescriptor) {
    if (includes.get(content) == null && excludes.get(content) == null) {
      return
    }

    // Gradle caches a compiled filter on first use. Never change the rules behind that cache.
    check(!locked.getBoolean(content)) { "Gradle has already used this repository." }

    // An empty include set rejects every module. Gradle uses null for an unrestricted repository.
    includes.set(content, null)
    excludes.set(content, null)
  }
}
