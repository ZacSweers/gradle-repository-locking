package dev.zacsweers.repositorylocking

import java.net.URI

private const val HEADER = "# repository-locks v1"

/** Serializes [locks] in repository search order with regexes stored verbatim. */
internal fun writeLock(locks: Locks): String {
  val text = buildString {
    appendLine(HEADER)

    for ((scope, repositories) in locks.toSortedMap()) {
      appendLine("scope\t$scope")

      for ((repository, rules) in repositories) {
        appendLine("repository\t$repository")
        for (rule in rules) {
          appendLine(rule.lockLine())
        }
      }
    }
  }

  require(readLock(text) == locks) { "Lock contains an invalid field" }
  return text
}

/** Returns one tab-separated rule with an optional module field. */
internal fun Rule.lockLine(): String = listOfNotNull(kind.name, group, module).joinToString("\t")

/** Parses a lockfile and rejects unknown formats, duplicate entries and invalid filters. */
internal fun readLock(text: String): Locks {
  val lines = text.lineSequence().iterator()
  require(lines.hasNext() && lines.next() == HEADER) { "Expected $HEADER" }

  val locks = mutableMapOf<String, MutableMap<String, MutableList<Rule>>>()
  var repositories: MutableMap<String, MutableList<Rule>>? = null
  var rules: MutableList<Rule>? = null

  var lineNumber = 1
  for (line in lines) {
    lineNumber++
    if (line.isEmpty()) {
      continue
    }

    val fields = line.split('\t')
    try {
      require(fields.size in 2..3)
      require(fields.none { field -> field.isBlank() || field.any(Char::isISOControl) })

      val (type, value) = fields
      when (type) {
        "scope" -> {
          require(fields.size == 2 && value !in locks && value.isScope())

          repositories = mutableMapOf()
          locks[value] = repositories
          rules = null
        }

        "repository" -> {
          requireNotNull(repositories) { "Missing scope" }
          require(fields.size == 2 && value !in repositories && value.isRepository())

          rules = mutableListOf()
          repositories[value] = rules
        }

        else -> {
          requireNotNull(rules) { "Missing repository" }
          val rule = parseRule(Kind.valueOf(type), value, fields.getOrNull(2))
          require(rule !in rules) { "Duplicate rule" }

          rules.add(rule)
        }
      }
    } catch (e: IllegalArgumentException) {
      throw IllegalArgumentException("Invalid repository lock at line $lineNumber", e)
    }
  }

  return locks
}

private fun parseRule(kind: Kind, group: String, module: String?): Rule {
  val requiresModule = kind == Kind.MODULE || kind == Kind.MODULE_REGEX
  require((module != null) == requiresModule)

  // Invalid patterns must fail before Gradle installs any filters.
  if (kind == Kind.GROUP_REGEX || kind == Kind.MODULE_REGEX) {
    Regex(group)
    if (module != null) {
      Regex(module)
    }
  }

  return Rule(kind, group, module)
}

// The second colon starts the Gradle project path, including the root path `:`.
private fun String.isScope(): Boolean =
  this in SETTINGS_SCOPES || startsWith("project::") || startsWith("buildscript::")

// Even a checkout-relative path such as file:./repo has a URI scheme.
private fun String.isRepository(): Boolean =
  this in BUILT_IN_REPOSITORY_IDS || URI.create(this).isAbsolute
