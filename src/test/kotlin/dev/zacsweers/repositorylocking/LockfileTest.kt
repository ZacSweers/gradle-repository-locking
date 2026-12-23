package dev.zacsweers.repositorylocking

import assertk.assertThat
import assertk.assertions.isEqualTo
import kotlin.test.Test
import kotlin.test.assertFailsWith

internal class LockfileTest {
  @Test
  fun roundTripPreservesPrecedence() {
    val locks =
      mapOf(
        "settings.buildscript" to
          mapOf(
            "mavenCentral" to listOf(Rule(Kind.PREFIX, "org")),
            "file:./repo" to listOf(Rule(Kind.MODULE_REGEX, "com\\.example", "a|b")),
            "google" to emptyList(),
          ),
        "project::" to emptyMap(),
      )

    val restored = readLock(writeLock(locks).replace("\n", "\r\n"))

    assertThat(restored).isEqualTo(locks)
    assertThat(restored.getValue("settings.buildscript").keys.toList())
      .isEqualTo(listOf("mavenCentral", "file:./repo", "google"))
    assertThat(readLock(writeLock(emptyMap()))).isEqualTo(emptyMap())
  }

  @Test
  fun malformedInputFailsClosed() {
    val header = "# repository-locks v1\n"
    val section = header + "scope\tproject::lib\nrepository\tgoogle\n"
    val malformedLocks =
      listOf(
        "",
        "# repository-locks v2",
        header + "repository\tgoogle",
        header + "scope\tproject:lib",
        header + "scope\tpluginManagement\nGROUP\ta",
        section + "repository\tgoogle",
        section + "scope\tproject::lib",
        section + "GROUP_REGEX\t[",
        section + "MODULE\ta",
        section + "GROUP\ta\tb",
        section + "GROUP\ta\nGROUP\ta",
        section + "UNKNOWN\ta",
      )

    for (text in malformedLocks) {
      assertFailsWith<IllegalArgumentException>(text) { readLock(text) }
    }
  }
}
