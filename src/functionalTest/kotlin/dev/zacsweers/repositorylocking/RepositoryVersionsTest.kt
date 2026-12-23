package dev.zacsweers.repositorylocking

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.doesNotContain
import assertk.assertions.isEqualTo
import java.io.File
import kotlin.test.Test

private const val TIMESTAMPED_VERSION = "1.0-20261108.071245-2"
private const val REDIRECT_MARKER = "<!-- do_not_remove: published-with-gradle-metadata -->"

/** Tests fixed versions, Maven snapshots and dynamic selectors during lock generation. */
internal class RepositoryVersionsTest : TestBuild() {
  private val resolutionsFile = reports.resolve("resolutions.txt")
  private val kotlinFilters = reports.resolve("repositories.gradle.kts")

  @Test
  fun uniqueMavenSnapshotsUseTheRequestedVersionForMetadataLookup() {
    verifySnapshot(redirected = false)
  }

  @Test
  fun redirectedSnapshotsRetainTheirParentOnOfflineRegeneration() {
    verifySnapshot(redirected = true)
  }

  private fun snapshotDirectory(module: String): File {
    // Maven serves timestamped files from the SNAPSHOT directory.
    val dir = root.resolve("repo/sample/$module/1.0-SNAPSHOT")
    dir.mkdirs()

    dir
      .resolve("maven-metadata.xml")
      .writeText(
        """
      <metadata>
        ${coordinates(module, "1.0-SNAPSHOT")}
        <versioning>
          <snapshot><timestamp>20261108.071245</timestamp><buildNumber>2</buildNumber></snapshot>
          <lastUpdated>20261108071245</lastUpdated>
        </versioning>
      </metadata>
    """
          .trimIndent(),
      )

    return dir
  }

  private fun verifySnapshot(redirected: Boolean) {
    val dir = snapshotDirectory("lib")
    pom("parent", "1.0", repository = "previous")

    val marker =
      if (redirected) {
        REDIRECT_MARKER
      } else {
        ""
      }
    dir
      .resolve("lib-$TIMESTAMPED_VERSION.pom")
      .writeText(
        """
      <project><modelVersion>4.0.0</modelVersion>
        <parent>${coordinates("parent", "1.0")}</parent>
        ${coordinates("lib", "1.0-SNAPSHOT")}
        $marker
      </project>
    """
          .trimIndent(),
      )

    // A redirect drops the parent from Gradle's descriptor, so recording needs the timestamped POM.
    if (redirected) {
      // The filename includes the timestamp, but the metadata declares the SNAPSHOT version.
      dir
        .resolve("lib-$TIMESTAMPED_VERSION.module")
        .writeGradleMetadata("sample", "lib", "1.0-SNAPSHOT")
    }
    dir.resolve("lib-$TIMESTAMPED_VERSION.jar").writeEmptyJar()

    MavenServer(root).use { server ->
      prepareBuild(server.url("repo"))
      // Both selectors resolve to the same files.
      for (version in listOf("1.0-SNAPSHOT", TIMESTAMPED_VERSION)) {
        val requested = "lib:$version"
        request(requested, "-PregenerateLocks").build()
        if (redirected) {
          assertThat(server.requests)
            .contains("/repo/sample/lib/1.0-SNAPSHOT/lib-$TIMESTAMPED_VERSION.module")
        }

        request(requested, "--offline", "-PregenerateLocks").build()
        val report = resolutionsFile.readText()
        assertThat(report).contains("sample:lib -> ${server.url("repo")}")
        assertThat(report).contains("sample:parent -> file:./previous")
      }
    }
  }

  @Test
  fun recordsTimestampedSnapshotParentsAndImports() {
    val references = listOf("parent", "bom")
    for (name in references) {
      val dir = snapshotDirectory(name)
      dir
        .resolve("$name-$TIMESTAMPED_VERSION.pom")
        .writeText(
          """
        <project><modelVersion>4.0.0</modelVersion>
          ${coordinates(name, "1.0-SNAPSHOT")}
          <packaging>pom</packaging>
        </project>
      """
            .trimIndent(),
        )
    }

    MavenServer(root).use { server ->
      prepareBuild(server.url("repo"))

      // Redirected POMs lose their parent and import sources from Gradle's descriptor.
      for ((name, marker) in listOf("plain" to "", "redirected" to REDIRECT_MARKER)) {
        val dir =
          root
            .resolve("repo")
            .writePom(
              "sample",
              name,
              "1.0",
              parent = "<parent>${coordinates("parent", "1.0-SNAPSHOT")}</parent>",
              body =
                """
            <dependencyManagement><dependencies>
              <dependency>${coordinates("bom", "1.0-SNAPSHOT")}<type>pom</type><scope>import</scope></dependency>
            </dependencies></dependencyManagement>
            $marker
          """,
            )

        if (marker.isNotEmpty()) {
          dir.resolve("$name-1.0.module").writeGradleMetadata("sample", name, "1.0")
        }
        dir.resolve("$name-1.0.jar").writeEmptyJar()

        request("$name:1.0", "-PregenerateLocks").build()
        request("$name:1.0", "-PregenerateLocks", "--offline").build()

        val report = resolutionsFile.readText()
        for (reference in references) {
          assertThat(server.requests)
            .contains("/repo/sample/$reference/1.0-SNAPSHOT/$reference-$TIMESTAMPED_VERSION.pom")
          assertThat(report).contains("sample:$reference -> ${server.url("repo")}")
        }
      }
    }
  }

  private fun prepareBuild(repository: String) {
    root
      .resolve("settings.gradle")
      .writeText(
        """
      $settingsPlugin
      dependencyResolutionManagement {
        repositories {
          maven { url = uri('previous') }
          maven { url = uri('$repository') }
        }
      }
    """
          .trimIndent(),
      )
    root
      .resolve("build.gradle")
      .writeText(resolveBuild("libraries providers.gradleProperty('requested').get()"))
  }

  @Test
  fun recordsFixedPrereleasesAndSnapshotsWithoutVersions() {
    prepareBuild("repo")
    pom("leaf", "2.0-rc1")
    pom("parent", "3.0-SNAPSHOT")

    val dependency =
      "<dependencies><dependency>${coordinates("leaf", "2.0-rc1")}</dependency></dependencies>"
    val parent = "<parent>${coordinates("parent", "3.0-SNAPSHOT")}</parent>"
    pom("app", "1.2-beta1+build.2", parent = parent, dependencies = dependency)

    request("app:1.2-beta1+build.2", "-PregenerateLocks").build()
    val resolutions = resolutionsFile.readText()
    for (module in listOf("app", "leaf", "parent")) {
      assertThat(resolutions).contains("sample:$module -> file:./repo")
    }

    val generated = lock.readText() + resolutions + kotlinFilters.readText()
    for (version in listOf("1.2-beta1+build.2", "2.0-rc1", "3.0-SNAPSHOT")) {
      assertThat(generated).doesNotContain(version)
    }

    request("app:1.2-beta1+build.2", "--isolated-projects", "--configuration-cache-problems=fail")
      .build()
  }

  @Test
  fun dynamicRequestsFailRecordingEvenWhenTheySelectARelease() {
    prepareBuild("repo")
    pom("previous", "1.0", repository = "previous")
    pom("leaf", "2.0")
    pom(
      "app",
      "1.0",
      dependencies =
        """
      <dependencies><dependency>${coordinates("leaf", "[1,3)")}</dependency></dependencies>
    """,
    )

    val outputs = listOf(lock, resolutionsFile, kotlinFilters)

    request("previous:[1.0]", "-PregenerateLocks").build()
    val original = outputs.map { it.readText() }

    val rejected = request("app:1.+", "-PregenerateLocks").buildAndFail()
    assertThat(rejected.output).contains("dynamic version")
    assertThat(rejected.output).contains("sample:app:1.+")
    assertThat(rejected.output).contains("sample:leaf:[1,3) requested by sample:app:1.0")
    assertThat(outputs.map { it.readText() }).isEqualTo(original)

    request("previous:+").build()
  }

  @Test
  fun checksParentAndImportedBomRequestsBeforeTheyBecomeFixedMetadata() {
    prepareBuild("repo")
    pom("platform", "2.0")
    pom("fixed", "1.0", parent = "<parent>${coordinates("platform", "[2.0]")}</parent>")

    request("fixed:1.0", "-PregenerateLocks").build()
    val previous = lock.readText()

    val range = coordinates("platform", "[1,3)")
    pom("inherited", "1.0", parent = "<parent>$range</parent>")
    pom(
      "imported",
      "1.0",
      dependencies =
        """
      <dependencyManagement><dependencies>
        <dependency>$range<type>pom</type><scope>import</scope></dependency>
      </dependencies></dependencyManagement>
    """,
    )

    for (name in listOf("inherited", "imported")) {
      val failure = request("$name:1.0", "-PregenerateLocks").buildAndFail()
      assertThat(failure.output).contains("dynamic version")
      assertThat(failure.output).contains("sample:platform:[1,3)")
      assertThat(failure.output).contains("sample:$name:1.0")
      assertThat(lock.readText()).isEqualTo(previous)
    }
  }

  @Test
  fun checksRichConstraintsAndWildcardRequestsBeforeSubstitution() {
    prepareBuild("repo")
    for (module in listOf("leaf", "strict", "preferred")) {
      pom(module, "2.0")
    }

    // Gradle treats an asterisk as literal, so force a known version to exercise the original
    // selector.
    root
      .resolve("build.gradle")
      .appendText(
        """

        configurations.libraries.resolutionStrategy.force('sample:leaf:2.0')
        dependencies {
          libraries('sample:strict') { version { strictly '[2,3)' } }
          libraries('sample:preferred') { version { prefer 'latest.release' } }
        }
        """
          .trimIndent(),
      )

    val rejected = request("leaf:2.*", "-PregenerateLocks").buildAndFail()
    assertThat(rejected.output).contains("sample:leaf:2.*")
    assertThat(rejected.output).contains("sample:strict:[2,3)")
    assertThat(rejected.output).contains("sample:preferred:latest.release")
  }

  private fun request(requested: String, vararg flags: String) =
    runner("-Prequested=sample:$requested", *flags)

  private fun coordinates(module: String, version: String) =
    mavenCoordinates("sample", module, version)

  private fun pom(
    module: String,
    version: String,
    parent: String = "",
    dependencies: String = "",
    repository: String = "repo",
  ) {
    val dir =
      root.resolve(repository).writePom("sample", module, version, "pom", parent, dependencies)
    dir.parentFile.writeMavenVersionListing(version)
  }
}
