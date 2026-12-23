package dev.zacsweers.repositorylocking

/** Whether this scope identifies a settings or project `buildscript` block. */
internal fun String.isBuildscriptScope(): Boolean =
  this == "settings.buildscript" || startsWith("buildscript:")

private val DEFAULT_EXCLUSIONS = setOf("app", "co", "com", "dev", "eu", "io", "net", "org")

/** Combines [observations] into content filters while preserving repository search order. */
internal fun minimize(
  observations: Set<Observation>,
  additionalExcludedSingleSegmentGroupPrefixes: Set<String>,
): Locks {
  for (segment in additionalExcludedSingleSegmentGroupPrefixes) {
    require(
      segment.isNotEmpty() &&
        segment.none { it.isWhitespace() || it.isISOControl() || it in ".:/\\" },
    ) {
      "Expected one group segment in additionalExcludedSingleSegmentGroupPrefixes, got '$segment'"
    }
  }

  val excluded = DEFAULT_EXCLUSIONS + additionalExcludedSingleSegmentGroupPrefixes

  val scopes = observations.groupBy { it.scope }.toSortedMap()
  val plugins = scopes["pluginManagement"].orEmpty()
  val scripts = scopes.filterKeys { it.isBuildscriptScope() }.values.flatten()

  return scopes.mapValues { (scope, entries) ->
    val repositories =
      entries.map(Observation::repository).distinct().associateWith { mutableListOf<Rule>() }
    val owners =
      entries.groupBy(Observation::module, Observation::repository).mapValues { it.value.toSet() }

    val prefixes = mutableMapOf<String, MutableSet<String>>()
    val groups = mutableMapOf<String, MutableSet<String>>()

    // Gradle copies plugin repositories onto each script classpath. Check for conflicts
    // with the other handler, but only emit rules for this handler's own observations.
    val visible =
      when {
        scope == "pluginManagement" -> entries + scripts
        scope.isBuildscriptScope() -> entries + plugins
        else -> entries
      }

    for ((_, repository, module) in visible) {
      groups.getOrPut(module.group, ::mutableSetOf).add(repository)

      for (prefix in module.group.prefixes()) {
        prefixes.getOrPut(prefix, ::mutableSetOf).add(repository)
      }
    }

    // A module seen at several repositories must get the same filter at each of them.
    // Combining it with a private rule would make the exclusive filters overlap.
    val modulesByOwners = owners.entries.groupBy({ it.value }, { it.key })
    for ((sources, modules) in modulesByOwners) {
      val rules =
        modules
          .map { (group, name) ->
            val prefix =
              group.prefixes().firstOrNull {
                it !in excluded && prefixes.getValue(it).size == 1
              }

            when {
              prefix != null -> Rule(Kind.PREFIX, prefix)
              groups.getValue(group).size == 1 -> Rule(Kind.GROUP, group)
              else -> Rule(Kind.MODULE, group, name)
            }
          }
          .distinct()

      val siblings = rules.groupBy { it.kind to it.parent }
      val compact = siblings.values.flatMap(::combineSiblings)

      for (source in sources) {
        repositories.getValue(source).addAll(compact)
      }
    }

    repositories.mapValues { (_, rules) ->
      rules.sortedWith(compareBy(Rule::group, Rule::module, Rule::kind))
    }
  }
}

/** Yields whole group prefixes from the first segment through the full group. */
private fun String.prefixes(): Sequence<String> = sequence {
  for (i in indices) {
    if (this@prefixes[i] == '.' && i > 0) {
      yield(substring(0, i))
    }
  }
  yield(this@prefixes)
}

/** The group for a module rule, or the prefix through the last dot for a group rule. */
private val Rule.parent: String
  get() =
    if (kind == Kind.MODULE) {
      group
    } else {
      group.take(group.lastIndexOf('.') + 1)
    }

// Leave room for the surrounding Gradle call when reading generated filters.
private const val MAX_PATTERN_LENGTH = 80

/** Combines related names such as sdk-core-js and sdk-core-jvm. */
private fun combineSiblings(rules: List<Rule>): List<Rule> {
  if (rules.size < 2) {
    return rules
  }

  val first = rules.first()
  val parent = first.parent
  val names = rules.map { it.module ?: it.group.removePrefix(parent) }

  // Keep simple group names like org.apache and org.apfloat separate.
  if (first.kind != Kind.MODULE && names.any { it.all(Char::isLetterOrDigit) }) {
    return rules
  }

  // Measure just the names so repeating the parent group never favors a regex.
  val pattern = alternatives(names)
  if (pattern.length >= names.sumOf { it.regexLiteral().length }) {
    return rules
  }

  val combined =
    if (first.kind == Kind.MODULE) {
      // includeModuleByRegex treats both the group and the module as patterns.
      Rule(Kind.MODULE_REGEX, first.group.regexLiteral(), pattern)
    } else {
      val suffix =
        if (first.kind == Kind.PREFIX) {
          "(\\..*)?"
        } else {
          ""
        }
      Rule(Kind.GROUP_REGEX, parent.regexLiteral() + pattern + suffix)
    }

  return if (maxOf(combined.group.length, combined.module.orEmpty().length) <= MAX_PATTERN_LENGTH) {
    listOf(combined)
  } else {
    rules
  }
}

/** Builds a regex that matches exactly the supplied names. */
private fun alternatives(names: List<String>): String {
  if (names.size == 1) {
    return names.single().regexLiteral()
  }

  val sorted = names.sorted()
  val flat = choice(sorted.map { it.regexLiteral() })

  // Splitting an escaped name could separate a metacharacter from its backslash.
  val prefix = sorted.sharedPrefix()
  val rest = sorted.map { it.drop(prefix.length) }
  val suffix = rest.reduce { a, b -> a.commonSuffixWith(b) }.atWordBoundary(suffix = true)
  val middles = rest.map { it.dropLast(suffix.length) }

  val factored = prefix.regexLiteral() + branches(middles) + suffix.regexLiteral()
  return if (factored.length < flat.length) {
    factored
  } else {
    flat
  }
}

private fun List<String>.sharedPrefix(): String {
  val prefix = reduce { a, b -> a.commonPrefixWith(b) }
  return prefix.atWordBoundary()
}

private fun String.atWordBoundary(suffix: Boolean = false): String {
  // A split at the separator produces sdk-(js|jvm) instead of sdk-j(s|vm).
  val words =
    if (suffix) {
      dropWhile(Char::isLetterOrDigit)
    } else {
      dropLastWhile(Char::isLetterOrDigit)
    }

  return if (words.isEmpty() && length > 1) {
    this
  } else {
    words
  }
}

/**
 * Matches a run of letters and digits or a run of separators. [branches] uses the first match, such
 * as `core` in `core-jvm` or `-` in `-jvm`.
 */
private val FIRST_PART = Regex("""[\p{L}\p{N}]+|[^\p{L}\p{N}]+""")

private fun branches(names: List<String>): String {
  val byEndings = mutableMapOf<List<String>, MutableList<String>>()
  val byFirstPart = names.groupBy { FIRST_PART.find(it)?.value.orEmpty() }

  for ((part, group) in byFirstPart) {
    // Keep multi-part module names together, as in (http-client|json-parser)-(js|jvm).
    val head =
      if (group.size == 1) {
        part
      } else {
        group.sharedPrefix().ifEmpty { part }
      }
    val endings = group.map { it.drop(head.length) }
    // (core|test)-(js|jvm) is valid only if both modules were observed on both targets.
    byEndings.getOrPut(endings, ::mutableListOf).add(head)
  }

  val choices = buildList {
    for ((endings, heads) in byEndings) {
      if (endings.singleOrNull() == "") {
        addAll(heads.map { it.regexLiteral() })
      } else {
        add(alternatives(heads) + alternatives(endings))
      }
    }
  }

  return choice(choices)
}

private fun choice(patterns: List<String>): String =
  when {
    patterns.size == 1 -> patterns.single()
    // An empty alternative means the build also resolved the name without this part.
    "" in patterns -> patterns.filter(String::isNotEmpty).joinToString("|", "(", ")?")
    else -> patterns.joinToString("|", "(", ")")
  }

/** Escapes regex metacharacters in a literal group or module name. */
internal fun String.regexLiteral(): String = buildString {
  for (character in this@regexLiteral) {
    if (character in "\\.^$|?*+()[]{}") {
      append('\\')
    }
    append(character)
  }
}
