package dev.zacsweers.repositorylocking

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.isNull
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import org.gradle.api.GradleException
import org.gradle.util.GradleVersion

internal class GradleVersionTest {
  @Test
  fun suppressionCannotBypassTheMinimumVersion() {
    val failure =
      assertFailsWith<GradleException> {
        checkGradleVersion(GradleVersion.version("9.6.1"), suppressWarning = true)
      }
    assertThat(failure.message.orEmpty()).contains("requires Gradle 9.7 or newer")
  }

  @Test
  fun testedVersionsAndTheirPatchesAreSilent() {
    for (version in listOf("9.7.0", "9.8.0", "9.9.0", "9.9.4")) {
      val gradle = GradleVersion.version(version)
      assertThat(checkGradleVersion(gradle, suppressWarning = false)).isNull()
    }
  }

  @Test
  fun newerVersionsWarnUnlessSuppressed() {
    for (version in listOf("9.10.0-rc-1", "9.10.0", "10.0.0")) {
      val gradle = GradleVersion.version(version)
      val warning = assertNotNull(checkGradleVersion(gradle, suppressWarning = false))
      assertThat(warning).contains("Gradle $version")
      assertThat(warning).contains("repositoryLocking.suppressGradleVersionWarning=true")
      assertThat(checkGradleVersion(gradle, suppressWarning = true)).isNull()
    }
  }
}
