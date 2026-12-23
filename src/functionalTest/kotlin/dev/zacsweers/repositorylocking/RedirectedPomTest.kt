package dev.zacsweers.repositorylocking

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import kotlin.test.Test

/** Tests repository attribution when a POM redirects Gradle to module metadata. */
internal class RedirectedPomTest : TestBuild() {
  @Test
  fun ignoresDuplicateParentPomsInRepositoriesWithoutEligibleMetadata() {
    val parent =
      "<parent><groupId>sample</groupId><artifactId>parent</artifactId><version>1</version></parent>"
    for (repository in listOf("modules", "artifacts", "maven")) {
      pom(repository, "parent", "<packaging>pom</packaging>")
    }

    module("maven", "child")
    pom("maven", "child", "$parent<!-- do_not_remove: published-with-gradle-metadata -->")

    root
      .resolve("settings.gradle")
      .writeText(
        """
      $settingsPlugin
      dependencyResolutionManagement {
        repositories {
          maven { url = uri('modules'); metadataSources { gradleMetadata() } }
          maven { url = uri('artifacts'); metadataSources { artifact() } }
          maven { url = uri('maven') }
        }
      }
    """
          .trimIndent(),
      )
    root.resolve("build.gradle").writeText(resolveBuild("libraries 'sample:child:1'"))

    fun verify(owner: String) {
      runner("-PregenerateLocks", "--offline").build()
      val report = reports.resolve("resolutions.txt").readText()
      assertThat(report).contains("sample:parent -> file:./$owner")

      runner("--offline").build()
    }

    verify("maven")
    pom("maven", "child", parent)
    verify("maven")

    // The first repository can supply the parent once Gradle can select it by its .module.
    module("modules", "parent")
    verify("modules")
  }

  @Test
  fun recordsParentAndImportedBomAfterRedirection() {
    // Gradle resolves the child's parent and imports before following the redirect.
    module("remote + cache", "child")
    // The standalone module has no POM.
    module("direct", "standalone")
    pom(
      "remote + cache",
      "child",
      """
      <parent><groupId>sample</groupId><artifactId>parent</artifactId><version>1</version></parent>
      <dependencyManagement><dependencies><dependency>
        <groupId>sample</groupId><artifactId>bom</artifactId><version>${'$'}{bom.version}</version>
        <type>pom</type><scope>import</scope>
      </dependency></dependencies></dependencyManagement>
      <!-- do_not_remove: published-with-gradle-metadata -->
      """
        .trimIndent(),
    )
    pom(
      "local",
      "parent",
      "<packaging>pom</packaging><properties><bom.version>1</bom.version></properties>",
    )
    pom("local", "bom", "<packaging>pom</packaging>")

    root
      .resolve("build.gradle")
      .writeText(resolveBuild("libraries 'sample:child:1'; libraries 'sample:standalone:1'"))

    MavenServer(root).use { server ->
      root
        .resolve("settings.gradle")
        .writeText(
          """
        $settingsPlugin
        dependencyResolutionManagement {
          repositories {
            ${server.repository("remote%20+%20cache")}
            maven { url = uri('local') }
            maven { url = uri('direct'); metadataSources { gradleMetadata() } }
          }
        }
      """
            .trimIndent(),
        )

      runner("-PregenerateLocks").build()
      assertThat(server.requests).contains("/remote + cache/sample/child/1/child-1.module")

      server.requests.clear()
      runner("-PregenerateLocks", "--offline").build()
      val report = reports.resolve("resolutions.txt").readText()
      assertThat(report).contains("sample:parent -> file:./local")
      assertThat(report).contains("sample:bom -> file:./local")
      assertThat(report).contains("sample:standalone -> file:./direct")

      runner("--offline").build()
      assertThat(server.requests).isEmpty()

      // The redirected metadata no longer carries the hash of its parent POM.
      val original = lock.readText()
      pom("another", "parent", "<packaging>pom</packaging>")
      root
        .resolve("settings.gradle")
        .appendText(
          "\ndependencyResolutionManagement.repositories.maven { url = uri('another') }",
        )

      val failure = runner("-PregenerateLocks", "--offline").buildAndFail()
      assertThat(failure.output).contains("Different cached POMs for sample:parent:1")
      assertThat(lock.readText()).isEqualTo(original)
    }
  }

  private fun module(repository: String, name: String) {
    val dir = root.resolve("$repository/sample/$name/1")
    dir.mkdirs()
    dir.resolve("$name-1.module").writeGradleMetadata("sample", name, "1")
    dir.resolve("$name-1.jar").writeEmptyJar()
  }

  private fun pom(repository: String, name: String, contents: String) {
    root.resolve(repository).writePom("sample", name, "1", body = contents)
  }
}
