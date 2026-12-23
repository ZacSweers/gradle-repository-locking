package dev.zacsweers.repositorylocking

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.doesNotContain
import assertk.assertions.isEqualTo
import kotlin.test.Test

internal class RepositoryDslTest {
  @Test
  fun aSingleNamespaceNeedsNoIntermediateVariables() {
    val repositories = mapOf("google" to listOf(Rule(Kind.PREFIX, "androidx")))
    val locks = mapOf("dependencyResolutionManagement" to repositories)

    assertThat(RepositoryDsl.KOTLIN.render(locks).trim())
      .isEqualTo(
        """
        // settings.gradle.kts
        dependencyResolutionManagement {
          repositories {
            exclusiveContent {
              forRepository { google() }
              filter {
                includeGroupAndSubgroups("androidx")
              }
            }
          }
        }
        """
          .trimIndent(),
      )
  }

  @Test
  fun selectedUnusedRepositoriesStayInPlaceAndDenyAllLookups() {
    val scope = "dependencyResolutionManagement"
    val url = "https://maven.emulator.wtf/releases"
    val declarations = mapOf(scope to listOf("mavenLocal", "mavenCentral", "google", url))
    val rules = mapOf("mavenCentral" to listOf(Rule(Kind.PREFIX, "org.example")))
    val locks = mapOf(scope to rules)
    val keep = setOf(url, "mavenCentral", "mavenLocal", "gradlePluginPortal")

    val export = locks.withUnusedRepositories(declarations, keep, keepAll = false)

    assertThat(locks.getValue(scope).keys.toList()).isEqualTo(listOf("mavenCentral"))
    for (dsl in RepositoryDsl.entries) {
      assertThat(dsl.render(export).trim())
        .isEqualTo(
          """
          // settings.${dsl.extension}
          dependencyResolutionManagement {
            repositories {
              mavenLocal().content { excludeGroupByRegex(".*") }
              exclusiveContent {
                forRepository { mavenCentral() }
                filter {
                  includeGroupAndSubgroups("org.example")
                }
              }
              maven { url = uri("$url") }.content { excludeGroupByRegex(".*") }
            }
          }
          """
            .trimIndent(),
        )
    }
  }

  @Test
  fun keepingAllRepositoriesIncludesUnusedScopesAndPreviouslyResolvedModules() {
    val declarations =
      mapOf(
        "pluginManagement" to listOf("gradlePluginPortal"),
        "buildscript::" to listOf("mavenCentral"),
      )
    val plugins = mapOf("file:./removed" to listOf(Rule(Kind.GROUP, "tools")))
    val locks = mapOf("pluginManagement" to plugins)

    val export = locks.withUnusedRepositories(declarations, emptySet(), keepAll = true)
    val script = RepositoryDsl.KOTLIN.render(export)

    assertThat(script).contains("gradlePluginPortal().content { excludeGroupByRegex(\".*\") }")
    assertThat(script).contains("mavenCentral().content { excludeGroupByRegex(\".*\") }")
    assertThat(script).contains("includeGroup(\"tools\")")
    assertThat(script).doesNotContain("exclusiveContent")
  }

  @Test
  fun sharedModulesHaveOneExclusiveFilter() {
    val shared = Rule(Kind.MODULE, "com.example", "shared")
    val repositories =
      mapOf(
        "mavenCentral" to listOf(shared, Rule(Kind.PREFIX, "org")),
        "google" to listOf(shared),
        "mavenLocal" to emptyList(),
      )
    val locks = mapOf("project::lib" to repositories)

    val kotlin = RepositoryDsl.KOTLIN.render(locks)
    assertThat(kotlin.trim())
      .isEqualTo(
        """
        // build.gradle.kts for project :lib
        repositories {
          val repo1 = mavenCentral()
          val repo2 = google()
          val repo3 = mavenLocal()
          repo3.content { excludeGroupByRegex(".*") }
          exclusiveContent {
            forRepositories(repo1, repo2)
            filter {
              includeModule("com.example", "shared")
            }
          }
          exclusiveContent {
            forRepositories(repo1)
            filter {
              includeGroupAndSubgroups("org")
            }
          }
        }
        """
          .trimIndent(),
      )

    val groovy = RepositoryDsl.GROOVY.render(locks)
    assertThat(groovy)
      .isEqualTo(kotlin.replace("build.gradle.kts", "build.gradle").replace("val repo", "def repo"))
  }

  @Test
  fun pluginManagementAllowsExplicitBuildscriptRepositories() {
    val plugins = mapOf("gradlePluginPortal" to listOf(Rule(Kind.GROUP, "plugins")))
    val scripts = mapOf("file:./foo%20bar" to listOf(Rule(Kind.GROUP_REGEX, "com\\.(foo|bar)")))
    val locks = mapOf("buildscript::" to scripts, "pluginManagement" to plugins)

    val export = RepositoryDsl.KOTLIN.render(locks)
    val settings = export.substringBefore("// build.gradle.kts")

    assertThat(settings).contains("pluginManagement {")
    assertThat(settings).contains("gradlePluginPortal().content {")
    assertThat(export).doesNotContain("exclusiveContent")
    assertThat(export).contains("buildscript {")
    assertThat(export).contains("rootDir.resolve(\"foo bar\").toURI()")
    assertThat(export).contains("includeGroupByRegex(\"com\\\\.(foo|bar)\")")

    val pluginsOnly = RepositoryDsl.KOTLIN.render(mapOf("pluginManagement" to plugins))
    assertThat(pluginsOnly).contains("exclusiveContent")
  }

  @Test
  fun unusedBuildscriptRepositoriesStillRequirePluginContentFilters() {
    val plugins = mapOf("gradlePluginPortal" to listOf(Rule(Kind.GROUP, "plugins")))
    val locks = mapOf("pluginManagement" to plugins)

    val export = RepositoryDsl.KOTLIN.render(locks, locks.keys + "buildscript::lib")

    assertThat(export).contains("gradlePluginPortal().content {")
    assertThat(export).doesNotContain("buildscript {")
  }

  @Test
  fun settingsScriptFiltersDoNotExcludePluginRepositories() {
    val plugins = mapOf("gradlePluginPortal" to listOf(Rule(Kind.MODULE, "example", "tool")))
    val scripts = mapOf("mavenCentral" to listOf(Rule(Kind.MODULE, "example", "helper")))
    val locks = mapOf("pluginManagement" to plugins, "settings.buildscript" to scripts)

    val export = RepositoryDsl.KOTLIN.render(locks)

    assertThat(export).contains("mavenCentral().content {")
    assertThat(export).doesNotContain("exclusiveContent")
  }

  @Test
  fun literalsEscapeTemplatesAndQuotes() {
    val repositories =
      mapOf("https://example.com/\$repo" to listOf(Rule(Kind.MODULE_REGEX, "test", "a\"|b\$foo")))
    val locks = mapOf("dependencyResolutionManagement" to repositories)

    for (dsl in RepositoryDsl.entries) {
      val export = dsl.render(locks)
      assertThat(export).contains("uri(\"https://example.com/\\\$repo\")")
      assertThat(export).contains("includeModuleByRegex(\"test\", \"a\\\"|b\\\$foo\")")
    }
  }
}
