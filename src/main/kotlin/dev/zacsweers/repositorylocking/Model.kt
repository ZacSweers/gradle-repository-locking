package dev.zacsweers.repositorylocking

/** Settings scopes in the order required by the generated script. */
internal val SETTINGS_SCOPES =
  listOf("pluginManagement", "settings.buildscript", "dependencyResolutionManagement")

/** Lockfile IDs that are also Gradle repository method names. */
internal val BUILT_IN_REPOSITORY_IDS =
  setOf("google", "mavenCentral", "gradlePluginPortal", "mavenLocal")

/** A group and module name shared by all versions of a dependency. */
internal data class Module(val group: String, val name: String)

/** A repository mapping or a problem that prevents lock generation. */
internal sealed interface ResolutionFinding

internal data class DynamicRequest(val description: String) : ResolutionFinding

/** A successful resolution in one repository handler. */
internal data class Observation(val scope: String, val repository: String, val module: Module) :
  ResolutionFinding

/** The supported subset of Gradle's inclusive repository filters. */
internal enum class Kind {
  PREFIX,
  GROUP,
  MODULE,
  GROUP_REGEX,
  MODULE_REGEX,
}

internal data class Rule(val kind: Kind, val group: String, val module: String? = null)

/** Rules by scope and repository, retaining the repository search order. */
internal typealias Locks = Map<String, Map<String, List<Rule>>>
