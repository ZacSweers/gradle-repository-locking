package dev.zacsweers.repositorylocking

import assertk.assertThat
import assertk.assertions.isEqualTo
import kotlin.test.Test
import kotlin.test.assertFailsWith

internal class RulesTest {
  private fun at(repo: String, group: String, name: String = "lib") =
    Observation("project::", repo, Module(group, name))

  @Test
  fun exclusionsRequireOneGroupSegment() {
    for (invalid in listOf("", "  ", "org.jetbrains", "abc def", "com:", "dev/")) {
      assertFailsWith<IllegalArgumentException>(invalid) {
        minimize(emptySet(), setOf("me", invalid))
      }
    }
  }

  @Test
  fun shortestUnambiguousPrefix() {
    val observations =
      setOf(
        at("a", "androidx.compose.ui"),
        at("a", "androidx.core"),
        at("b", "androidxtra"),
        at("a", "io.sample.client"),
        at("b", "com.example.test"),
        at("c", "dev.zacsweers.tool"),
        at("d", "org.jetbrains.kotlin"),
        at("d", "org"),
        at("e", "app.cash.sqldelight"),
        at("e", "app.cash.turbine"),
        at("e", "eu.jrie.jetbrains"),
        at("e", "net.example.tools"),
        at("e", "co.example.tools"),
        at("e", "me.example.tools"),
      )

    val rules = minimize(observations, setOf("me")).getValue("project::")

    assertThat(rules.keys.toList()).isEqualTo(listOf("a", "b", "c", "d", "e"))
    assertThat(rules.getValue("a"))
      .isEqualTo(listOf(Rule(Kind.PREFIX, "androidx"), Rule(Kind.PREFIX, "io.sample")))
    assertThat(rules.getValue("b"))
      .isEqualTo(listOf(Rule(Kind.PREFIX, "androidxtra"), Rule(Kind.PREFIX, "com.example")))
    assertThat(rules.getValue("c")).isEqualTo(listOf(Rule(Kind.PREFIX, "dev.zacsweers")))
    assertThat(rules.getValue("d"))
      .isEqualTo(listOf(Rule(Kind.GROUP, "org"), Rule(Kind.PREFIX, "org.jetbrains")))
    assertThat(rules.getValue("e"))
      .isEqualTo(
        listOf(
          Rule(Kind.PREFIX, "app.cash"),
          Rule(Kind.PREFIX, "co.example"),
          Rule(Kind.PREFIX, "eu.jrie"),
          Rule(Kind.PREFIX, "me.example"),
          Rule(Kind.PREFIX, "net.example"),
        ),
      )
  }

  @Test
  fun conflictingDescendantsForceExactGroupWithinScope() {
    val observations =
      setOf(
        at("a", "org.example"),
        at("b", "org.example.lib.ext"),
        at("b", "org.example").copy(scope = "pluginManagement"),
      )

    val locks = minimize(observations, emptySet())
    val project = locks.getValue("project::")

    assertThat(project.getValue("a")).isEqualTo(listOf(Rule(Kind.GROUP, "org.example")))
    assertThat(project.getValue("b")).isEqualTo(listOf(Rule(Kind.PREFIX, "org.example.lib")))
    assertThat(locks.getValue("pluginManagement").getValue("b"))
      .isEqualTo(listOf(Rule(Kind.PREFIX, "org.example")))
  }

  @Test
  fun pluginRepositoriesShareEachScriptClasspath() {
    val observations =
      setOf(
        at("plugins", "example", "tool").copy(scope = "pluginManagement"),
        at("scripts", "example", "helper").copy(scope = "buildscript::lib"),
        at("settings", "example.settings").copy(scope = "settings.buildscript"),
        at("scripts", "separate.a").copy(scope = "buildscript::lib"),
        at("settings", "separate.b").copy(scope = "settings.buildscript"),
      )

    val locks = minimize(observations, emptySet())

    assertThat(locks.getValue("pluginManagement"))
      .isEqualTo(
        mapOf("plugins" to listOf(Rule(Kind.MODULE, "example", "tool"))),
      )
    assertThat(locks.getValue("buildscript::lib"))
      .isEqualTo(
        mapOf(
          "scripts" to
            listOf(Rule(Kind.MODULE, "example", "helper"), Rule(Kind.PREFIX, "separate")),
        ),
      )
    assertThat(locks.getValue("settings.buildscript"))
      .isEqualTo(
        mapOf(
          "settings" to
            listOf(Rule(Kind.PREFIX, "example.settings"), Rule(Kind.PREFIX, "separate")),
        ),
      )
  }

  @Test
  fun sharedModulesStaySeparateFromPrivateAlternatives() {
    val observations =
      setOf(
        at("a", "org.example", "private.a.b"),
        at("a", "org.example", "private.b+"),
        at("a", "org.example", "shared"),
        at("b", "org.example", "shared"),
        at("c", "org.example", "other"),
      )

    val rules = minimize(observations, emptySet()).getValue("project::")
    val shared = Rule(Kind.MODULE, "org.example", "shared")

    assertThat(rules.getValue("a"))
      .isEqualTo(
        listOf(
          shared,
          Rule(Kind.MODULE_REGEX, "org\\.example", "private\\.(a\\.b|b\\+)"),
        ),
      )
    assertThat(rules.getValue("b")).isEqualTo(listOf(shared))
    assertThat(rules.getValue("c")).isEqualTo(listOf(Rule(Kind.MODULE, "org.example", "other")))

    val reversed = minimize(observations.reversed().toSet(), emptySet())
    assertThat(reversed.getValue("project::")).isEqualTo(rules)
  }

  @Test
  fun unrelatedModulesUseTheirLiteralNames() {
    val observations =
      setOf(
        at("a", "org.example", "a.b"),
        at("a", "org.example", "b+"),
        at("b", "org.example", "other"),
      )
    val rules = minimize(observations, emptySet()).getValue("project::")

    assertThat(rules.getValue("a"))
      .isEqualTo(
        listOf(
          Rule(Kind.MODULE, "org.example", "a.b"),
          Rule(Kind.MODULE, "org.example", "b+"),
        ),
      )
  }

  @Test
  fun siblingGroupsStayReadableInBothExportsAndTheLockfile() {
    val groups = listOf("org.slf4j", "org.apache", "org.apfloat", "org.junit", "org.jetbrains")
    val observations = groups.map { at("mavenCentral", it) }.toSet()
    val locks = minimize(observations, emptySet())
    val expected = groups.sorted().map { Rule(Kind.PREFIX, it) }

    assertThat(locks.getValue("project::").getValue("mavenCentral")).isEqualTo(expected)
    assertThat(readLock(writeLock(locks))).isEqualTo(locks)

    for (dsl in RepositoryDsl.entries) {
      val calls = dsl.render(locks).lines().map(String::trim).filter { it.startsWith("include") }
      assertThat(calls).isEqualTo(groups.sorted().map { "includeGroupAndSubgroups(\"$it\")" })
    }
  }

  @Test
  fun unrelatedNamesDoNotGetBundledWithACommonPrefix() {
    val groups = listOf("commons-codec", "commons-io", "commons-logging", "jakarta", "javax")
    val observations = groups.map { at("a", it) }.toSet()
    val locks = minimize(observations, emptySet())

    assertThat(locks.getValue("project::").getValue("a"))
      .isEqualTo(groups.map { Rule(Kind.PREFIX, it) })
  }

  @Test
  fun unrelatedExactGroupsStaySeparate() {
    val groups = listOf("org.apache", "org.apfloat")
    val observations = groups.flatMap { listOf(at("a", it), at("b", "$it.tools")) }.toSet()
    val rules = minimize(observations, emptySet()).getValue("project::")

    assertThat(rules.getValue("a")).isEqualTo(groups.map { Rule(Kind.GROUP, it) })
  }

  @Test
  fun longListsOfRelatedNamesUseDirectRules() {
    val names = (1..40).map { "sdk-feature-$it" }
    val modules = names.map { at("a", "org.example", it) } + at("b", "org.example", "other")
    val groups = names.map { at("a", "com.$it") }
    val rules = minimize((modules + groups).toSet(), emptySet()).getValue("project::")

    assertThat(rules.getValue("a"))
      .isEqualTo(
        names.sorted().map { Rule(Kind.PREFIX, "com.$it") } +
          names.sorted().map { Rule(Kind.MODULE, "org.example", it) },
      )
  }

  @Test
  fun commonModulePrefixesAndSuffixesAreWrittenOnce() {
    val names = listOf("firebase-auth", "firebase-analytics", "firebase-messaging")

    assertThat(modulePattern(names)).isEqualTo("firebase-(analytics|auth|messaging)")
    assertThat(modulePattern(listOf("core-jvm", "test-jvm"))).isEqualTo("(core|test)-jvm")
    assertThat(modulePattern(listOf("lib.core+jvm", "lib.test+jvm")))
      .isEqualTo("lib\\.(core|test)\\+jvm")
  }

  @Test
  fun completeTargetMatrixSharesBothAlternatives() {
    val names =
      listOf("core", "test").flatMap { module ->
        listOf("jvm", "iosarm64", "iossimulatorarm64").map { "kotlinx-coroutines-$module-$it" }
      }
    val pattern = "kotlinx-coroutines-(core|test)-(iosarm64|iossimulatorarm64|jvm)"

    assertThat(modulePattern(names)).isEqualTo(pattern)
    assertThat(modulePattern(names.reversed())).isEqualTo(pattern)
  }

  @Test
  fun multiPartModulesShareTheirCommonTargets() {
    val names =
      listOf(
        "sdk-http-client-js",
        "sdk-http-client-jvm",
        "sdk-json-parser-js",
        "sdk-json-parser-jvm",
      )

    assertThat(modulePattern(names)).isEqualTo("sdk-(http-client|json-parser)-(js|jvm)")
  }

  @Test
  fun commonLiteralsCannotIntroduceRegexOperators() {
    val names = listOf("sdk(1).core+", "sdk(1).core+-jvm", "sdk(1).test+", "sdk(1).test+-jvm")
    val pattern = modulePattern(names)
    val probes = names + listOf("sdk1.core+", "sdk(1)Xcore+", "sdk(1).test", "sdk(1).test+-jvm-jvm")

    assertThat(probes.filter(Regex(pattern)::matches), pattern).isEqualTo(names)
  }

  @Test
  fun factoredGroupNamesPreserveSubgroupBoundaries() {
    val groups =
      listOf("com.sdk-core-js", "com.sdk-core-jvm", "com.sdk-test-js", "com.sdk-test-jvm")
    val observations = groups.map { at("a", it) }.toSet()
    val children = groups.map { "$it.internal" }
    val probes =
      groups + children + listOf("com.sdk-test-jvmx", "com.sdk-core-ios", "comXsdk-test-js")

    val prefix = minimize(observations, emptySet()).getValue("project::").getValue("a").single()
    assertThat(prefix).isEqualTo(Rule(Kind.GROUP_REGEX, """com\.sdk-(core|test)-(js|jvm)(\..*)?"""))
    assertThat(probes.filter(Regex(prefix.group)::matches)).isEqualTo(groups + children)

    // A different owner for each subgroup forces exact matches on the parents.
    val split = observations + children.map { at("b", it) }
    val exact = minimize(split, emptySet()).getValue("project::").getValue("a").single()
    assertThat(exact).isEqualTo(Rule(Kind.GROUP_REGEX, """com\.sdk-(core|test)-(js|jvm)"""))
    assertThat(probes.filter(Regex(exact.group)::matches)).isEqualTo(groups)
  }

  @Test
  fun nestedAlternativesKeepTheirOwnTargets() {
    val names = listOf("sdk-core-android", "sdk-core-jvm", "sdk-test-js", "sdk-test-jvm")
    assertThat(modulePattern(names)).isEqualTo("sdk-(core-(android|jvm)|test-(js|jvm))")
  }

  @Test
  fun everySubsetOfTheTargetMatrixMatchesExactlyItsObservedModules() {
    val matrix =
      listOf("core", "test", "test+support").flatMap { module ->
        listOf("", "-jvm", "-wasm.js").map { "sdk-$module$it" }
      }
    val probes =
      matrix + listOf("sdk-", "sdk-test-jvm-jvm", "sdk-core-wasmXjs", "sdk-testtsupport", "other")

    for (mask in 1 until (1 shl matrix.size)) {
      val observed = matrix.filterIndexed { i, _ -> mask and (1 shl i) != 0 }
      if (observed.size < 2) {
        continue
      }

      val pattern = modulePattern(observed)
      assertThat(probes.filter(Regex(pattern)::matches), pattern).isEqualTo(observed)
    }
  }

  private fun modulePattern(names: List<String>): String {
    // A second repository in the same group forces module rules.
    val observations =
      names.map { at("a", "org.example", it) }.toSet() + at("b", "org.example", "other")

    val rule = minimize(observations, emptySet()).getValue("project::").getValue("a").single()
    assertThat(rule.kind).isEqualTo(Kind.MODULE_REGEX)

    return checkNotNull(rule.module)
  }
}
