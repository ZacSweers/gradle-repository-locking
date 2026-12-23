package dev.zacsweers.repositorylocking

import java.net.URI

/** Gradle script languages supported by the repository filter export. */
internal enum class RepositoryDsl(val extension: String, val variableKeyword: String) {
  KOTLIN("gradle.kts", "val"),
  GROOVY("gradle", "def");

  val fileName = "repositories.$extension"
}

/** Keep selected declarations in the script without granting them any new lookups. */
internal fun Locks.withUnusedRepositories(
  declarations: Map<String, List<String>>,
  keep: Set<String>,
  keepAll: Boolean,
): Locks {
  if (!keepAll && keep.isEmpty()) {
    return this
  }

  val export = toMutableMap()
  for ((scope, ids) in declarations) {
    val rules = this[scope].orEmpty()
    // Gradle adds the Plugin Portal even when the build uses no external plugins.
    // Omit an empty pluginManagement block unless the user asked to keep a repository.
    if (scope == "pluginManagement" && rules.isEmpty() && ids.none { it in keep }) {
      continue
    }

    val selected = ids.filter { keepAll || it in keep || it in rules }
    if (selected.isNotEmpty()) {
      // A repository may have supplied dependencies before the build removed it.
      export[scope] = (selected + rules.keys).associateWith { rules[it].orEmpty() }
    }
  }
  return export
}

/** Renders one block per repository handler, with settings blocks first. */
internal fun RepositoryDsl.render(locks: Locks, declaredScopes: Set<String> = locks.keys): String =
  buildString {
    // Even unused script repositories conflict with exclusive plugin management.
    val hasBuildscript = declaredScopes.any(String::isBuildscriptScope)
    val scopes = SETTINGS_SCOPES.filter { it in locks } + (locks.keys - SETTINGS_SCOPES).sorted()

    for (scope in scopes) {
      if (isNotEmpty()) {
        appendLine()
      }

      if (scope in SETTINGS_SCOPES) {
        appendLine("// settings.$extension")
      } else {
        appendLine("// build.$extension for project " + scope.substringAfter(':'))
      }

      val wrapper =
        when {
          scope.startsWith("project:") -> null
          scope.isBuildscriptScope() -> "buildscript"
          else -> scope
        }

      // Exclusive script filters would also exclude matching modules from copied plugin
      // repositories.
      val exclusive =
        when {
          scope == "pluginManagement" -> !hasBuildscript
          scope.isBuildscriptScope() -> "pluginManagement" !in locks
          else -> true
        }

      val block = repositoriesBlock(locks.getValue(scope), exclusive)
      if (wrapper == null) {
        appendLine(block)
      } else {
        appendLine("$wrapper {")
        appendLine(block.prependIndent("  "))
        appendLine("}")
      }
    }
  }

private fun RepositoryDsl.repositoriesBlock(
  repositories: Map<String, List<Rule>>,
  exclusive: Boolean,
): String = buildString {
  appendLine("repositories {")

  val owners = mutableMapOf<Rule, MutableList<String>>()
  for ((id, rules) in repositories) {
    for (rule in rules) {
      owners.getOrPut(rule, ::mutableListOf).add(id)
    }
  }

  // An exclusive filter excludes every repository outside its forRepositories set.
  // Shared modules need references to the same repository in multiple filters.
  val shared = exclusive && owners.values.any { it.size > 1 }
  val references = mutableMapOf<String, String>()

  for ((index, entry) in repositories.entries.withIndex()) {
    val (id, rules) = entry
    val declaration = repositoryDeclaration(id)
    val reference =
      if (shared) {
        "repo${index + 1}"
      } else {
        declaration
      }
    references[id] = reference

    if (shared) {
      appendLine("  $variableKeyword $reference = $declaration")
    }

    when {
      rules.isEmpty() -> appendLine("  $reference.content { excludeGroupByRegex(\".*\") }")
      !exclusive -> {
        appendLine("  $declaration.content {")
        rules.forEach { appendLine("    " + it.includeCall()) }
        appendLine("  }")
      }
      !shared -> appendExclusiveFilter("forRepository { $declaration }", rules)
    }
  }

  if (shared) {
    val rulesByOwners = owners.entries.groupBy({ it.value }, { it.key })
    for ((ids, rules) in rulesByOwners) {
      val targets = ids.map(references::getValue)
      appendExclusiveFilter("forRepositories(${targets.joinToString()})", rules)
    }
  }

  append("}")
}

private fun StringBuilder.appendExclusiveFilter(target: String, rules: List<Rule>) {
  appendLine("  exclusiveContent {")
  appendLine("    $target")
  appendLine("    filter {")
  rules.forEach { appendLine("      " + it.includeCall()) }
  appendLine("    }")
  appendLine("  }")
}

private fun RepositoryDsl.repositoryDeclaration(id: String): String {
  if (id in BUILT_IN_REPOSITORY_IDS) {
    return "$id()"
  }

  val url = id.removePrefix(CUSTOM_MAVEN_LOCAL)

  val method =
    if (id == url) {
      "maven"
    } else {
      "mavenLocal"
    }

  val value =
    if (url.startsWith("file:./")) {
      // Lockfile paths are relative to the build root even in subproject scripts.
      val path = URI.create(url).schemeSpecificPart.removePrefix("./").quoted()
      val file =
        when (this) {
          RepositoryDsl.KOTLIN -> "rootDir.resolve($path)"
          RepositoryDsl.GROOVY -> "new File(rootDir, $path)"
        }
      "$file.toURI()"
    } else {
      "uri(${url.quoted()})"
    }

  return "$method { url = $value }"
}

private fun Rule.includeCall(): String {
  val method =
    when (kind) {
      Kind.PREFIX -> "includeGroupAndSubgroups"
      Kind.GROUP -> "includeGroup"
      Kind.MODULE -> "includeModule"
      Kind.GROUP_REGEX -> "includeGroupByRegex"
      Kind.MODULE_REGEX -> "includeModuleByRegex"
    }

  return listOfNotNull(group, module).joinToString(prefix = "$method(", postfix = ")") {
    it.quoted()
  }
}

/** Returns a double-quoted string literal valid in Kotlin and Groovy. */
private fun String.quoted(): String = buildString {
  append('"')
  for (character in this@quoted) {
    when {
      character in "\\\"$" -> append('\\').append(character)
      character.isISOControl() -> append("\\u").append(character.code.toString(16).padStart(4, '0'))
      else -> append(character)
    }
  }
  append('"')
}
