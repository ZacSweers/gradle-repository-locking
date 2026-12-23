package dev.zacsweers.repositorylocking

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isTrue
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import kotlin.test.Test
import org.gradle.testkit.runner.GradleRunner

/** Exercises Gradle's repository selection with real Maven metadata and artifacts. */
internal class RepositoryLockingFunctionalTest : TestBuild() {
  private val settings = root.resolve("settings.gradle")
  private val build = root.resolve("build.gradle")

  private val toolSettings =
    """
    pluginManagement {
      repositories {
        $pluginRepository
        maven { url = uri("${root.resolve("plugins").toURI()}") }
      }
    }
    $plugin
  """
      .trimIndent()

  private val metadataRepositories =
    mapOf(
      "app" to "libraries",
      "parent" to "parents",
      "bom" to "platforms",
      "leaf" to "libraries",
    )

  @Test
  fun crossRepositoryMetadata() {
    publishMetadataGraph()
    metadataBuild { "maven { url = uri('$it') }" }

    runner("-PregenerateLocks").build()
    val resolutions = reports.resolve("resolutions.txt").readText()
    for ((module, repository) in metadataRepositories) {
      assertThat(resolutions)
        .contains("dependencyResolutionManagement example:$module -> file:./$repository")
    }

    val generated = lock.readText()
    runner("--offline").build()
    assertThat(lock.readText()).isEqualTo(generated)
    assertThat(root.resolve("build/libs").list()!!.sorted())
      .isEqualTo(listOf("app-1.jar", "leaf-1.jar"))
  }

  @Test
  fun offlineRegenerationRetainsRemoteParentAndBom() {
    publishMetadataGraph()

    MavenServer(root).use { server ->
      metadataBuild { server.repository(it) }
      runner("-PregenerateLocks").build()

      val generated = lock.readText()
      val resolutions = reports.resolve("resolutions.txt").readText()
      for ((module, repository) in metadataRepositories) {
        assertThat(server.requests).contains("/$repository/example/$module/1/$module-1.pom")
        assertThat(resolutions).contains("example:$module -> ${server.url(repository)}")
      }

      server.requests.clear()
      lock.delete()
      runner("-PregenerateLocks", "--offline").build()
      assertThat(server.requests).isEmpty()
      assertThat(lock.readText()).isEqualTo(generated)
      assertThat(reports.resolve("resolutions.txt").readText()).isEqualTo(resolutions)

      // Without a metadata cache the build must fetch every POM from its original owner.
      runner().withTestKitDir(root.resolve("cold-home")).build()
      for ((module, repository) in metadataRepositories) {
        val path = "/example/$module/1/$module-1.pom"
        assertThat(server.requests.filter { it.endsWith(path) })
          .isEqualTo(listOf("/$repository$path"))
      }
    }
  }

  @Test
  fun cachedImportFromRemovedMirrorRequiresFreshResolution() {
    publishMetadataGraph()
    root.resolve("platforms").copyRecursively(root.resolve("mirror"))

    MavenServer(root).use { server ->
      metadataBuild {
        server.repository(
          if (it == "platforms") {
            "mirror"
          } else {
            it
          },
        )
      }

      runner("-PregenerateLocks").build()
      val original = lock.readText()

      // Gradle can reuse the app descriptor without looking up its imported BOM again.
      metadataBuild { server.repository(it) }
      val failure = runner("-PregenerateLocks", "--offline").buildAndFail()
      assertThat(failure.output).contains("example:bom:1")
      assertThat(failure.output).contains("example:app:1")
      assertThat(failure.output).contains("--refresh-dependencies")
      assertThat(lock.readText()).isEqualTo(original)

      runner("-PregenerateLocks", "--refresh-dependencies").build()
      assertThat(reports.resolve("resolutions.txt").readText())
        .contains("example:bom -> ${server.url("platforms")}")
    }
  }

  @Test
  fun cachedParentRespectsCurrentContentFilters() {
    MavenServer(root).use { server ->
      for (repository in listOf("first", "second")) {
        publish(repository, "parent", packaging = "pom")
      }

      for ((index, origin) in listOf("first", "second", "first").withIndex()) {
        val child = "child$index"
        publish("first", child, parent = "<parent>${coordinates("parent")}</parent>")

        val filter =
          if (origin == "second") {
            "content { excludeModule 'example', 'parent' }"
          } else {
            ""
          }

        settings.writeText(
          """
          $settingsPlugin
          dependencyResolutionManagement {
            repositories {
              ${server.repository("first", filter)}
              ${server.repository("second")}
            }
          }
        """
            .trimIndent(),
        )
        build.writeText(resolve(child))

        runner("-PregenerateLocks").build()
        val report = reports.resolve("resolutions.txt").readText()
        assertThat(report).contains("example:parent -> ${server.url(origin)}")
      }
    }
  }

  @Test
  fun excludedCachedParentFailsEvenWithOneRepository() {
    publish("libs", "parent", packaging = "pom")
    publish("libs", "child", parent = "<parent>${coordinates("parent")}</parent>")
    settings.writeText(settingsPlugin)

    MavenServer(root).use { server ->
      fun writeBuild(filter: String) {
        build.writeText(
          "repositories { ${server.repository("libs", filter)} }\n" + resolve("child"),
        )
      }

      writeBuild("")
      runner("-PregenerateLocks").build()
      val original = lock.readText()

      // Gradle can reuse the child's cached descriptor without resolving the parent again.
      writeBuild("content { excludeModule 'example', 'parent' }")
      val failure = runner("-PregenerateLocks", "--offline").buildAndFail()
      assertThat(failure.output).contains("example:parent:1")
      assertThat(failure.output).contains("--refresh-dependencies")
      assertThat(lock.readText()).isEqualTo(original)
    }
  }

  @Test
  fun mixedFileAndRemoteMetadataIsPortableAcrossRuns() {
    publishMetadataGraph()

    MavenServer(root).use { server ->
      metadataBuild {
        if (it == "libraries") {
          server.repository(it)
        } else {
          "maven { url = uri('$it') }"
        }
      }

      runner("-PregenerateLocks").build()
      val original = lock.readText()

      runner("-PregenerateLocks", "--offline").build()
      assertThat(lock.readText()).isEqualTo(original)
    }
  }

  private fun publishMetadataGraph() {
    // Neither the parent nor the imported BOM appears on the runtime classpath.
    publish(
      "parents",
      "parent",
      packaging = "pom",
      body =
        """
      <properties><bom.version>1</bom.version></properties>
    """,
    )

    publish(
      "platforms",
      "bom",
      packaging = "pom",
      body =
        """
      <dependencyManagement><dependencies>
        ${dependency("leaf")}
      </dependencies></dependencyManagement>
    """,
    )

    publish(
      "libraries",
      "app",
      parent = "<parent>${coordinates("parent")}</parent>",
      body =
        """
      <dependencyManagement><dependencies>
        <dependency>${coordinates("bom", "\${bom.version}")}<type>pom</type><scope>import</scope></dependency>
      </dependencies></dependencyManagement>
      <dependencies>${dependency("leaf", version = null)}</dependencies>
    """,
    )

    publish("libraries", "leaf")
  }

  private fun metadataBuild(repository: (String) -> String) {
    settings.writeText(
      """
      $settingsPlugin
      dependencyResolutionManagement {
        repositories {
          ${metadataRepositories.values.distinct().joinToString("\n", transform = repository)}
        }
      }
    """
        .trimIndent(),
    )
    build.writeText(resolve("app"))
  }

  @Test
  fun includedBuildsRecordOnlyTheirOwnResolutions() {
    // Both root projects use the same repository name, URL, configuration and task path.
    publish("shared", "app")
    publish("shared", "tool")

    val included = root.resolve("tools")
    included.mkdir()
    val shared = root.resolve("shared").toURI()
    val repositories =
      "dependencyResolutionManagement { repositories { maven { url = uri('$shared') } } }"
    settings.writeText("$settingsPlugin\n$repositories\nincludeBuild 'tools'")
    included.resolve("settings.gradle").writeText("$settingsPlugin\n$repositories")
    build.writeText(resolve("app"))
    included.resolve("build.gradle").writeText(resolve("tool"))

    runner(":tools:resolve", "--offline", "-PregenerateLocks").build()

    fun modules(directory: File) =
      directory.resolve("build/reports/repository-locking/resolutions.txt").readLines().map {
        it.substringBefore(" -> ")
      }

    val lockingModules = lockingPluginResolutions.map { it.substringBefore(" -> ") }
    assertThat(modules(root))
      .isEqualTo(listOf("dependencyResolutionManagement example:app") + lockingModules)
    assertThat(modules(included))
      .isEqualTo(listOf("dependencyResolutionManagement example:tool") + lockingModules)

    root.resolve("shared/example/tool").writeMavenVersionListing("1")
    included.resolve("build.gradle").writeText(resolve("tool", version = "+"))

    val failure = runner(":tools:resolve", "--offline", "-PregenerateLocks").buildAndFail()
    assertThat(failure.output).contains("build ':tools'")
    assertThat(failure.output).contains("example:tool:+")
  }

  @Test
  fun parallelProjectsShareOneRecording() {
    settings.writeText(
      """
      $settingsPlugin
      include 'one', 'two', 'three', 'four'
      dependencyResolutionManagement {
        repositories {
          maven { url = uri('primary') }
          maven { url = uri('fallback') }
        }
      }
      def primary = dependencyResolutionManagement.repositories.first()
      gradle.settingsEvaluated { primary.metadataSources { artifact() } }
    """
        .trimIndent(),
    )

    publish("primary", "shared")
    for (name in listOf("one", "two", "three", "four")) {
      publish("fallback", name)
      val project = root.resolve(name)
      project.mkdir()
      project.resolve("build.gradle").writeText(resolve(name, "shared"))
    }

    val flags = arrayOf("-PregenerateLocks", "--offline", "--parallel", "--max-workers=4")
    runner(*flags).build()

    // The shared module appears once, in repository order regardless of which task finished first.
    val original = lock.readText()
    val resolutions = reports.resolve("resolutions.txt").readLines()
    assertThat(resolutions)
      .isEqualTo(
        listOf(
          "dependencyResolutionManagement example:shared -> file:./primary",
          "dependencyResolutionManagement example:four -> file:./fallback",
          "dependencyResolutionManagement example:one -> file:./fallback",
          "dependencyResolutionManagement example:three -> file:./fallback",
          "dependencyResolutionManagement example:two -> file:./fallback",
        ) + lockingPluginResolutions,
      )

    for (name in listOf("one", "two")) {
      root.resolve("fallback/example/$name").writeMavenVersionListing("1")
      root.resolve("$name/build.gradle").writeText(resolve(name, version = "+"))
    }

    val failure = runner(*flags).buildAndFail()
    assertThat(failure.output).contains("example:one:+")
    assertThat(failure.output).contains("example:two:+")
    assertThat(lock.readText()).isEqualTo(original)
    assertThat(reports.resolve("resolutions.txt").readLines()).isEqualTo(resolutions)
  }

  @Test
  fun isolatedProjectsResolveIdenticallyNamedRepositoriesInTheirOwnScopes() {
    settings.writeText("$settingsPlugin\ninclude 'alpha', 'beta'")

    for (name in listOf("alpha", "beta")) {
      publish("$name/repo", "helper")
      publish("$name/repo", "parent", packaging = "pom")
      publish("$name/repo", "app", parent = "<parent>${coordinates("parent")}</parent>")

      val script =
        """
        buildscript {
          def repo = repositories.maven { url = uri('repo') }
          repo.metadataSources { mavenPom() }
          dependencies { classpath 'example:helper:1' }
        }
        repositories { maven { url = uri('repo') } }
        """
          .trimIndent()

      // Resolve during configuration while the other project can still be declaring repositories.
      root
        .resolve("$name/build.gradle")
        .writeText(script + "\n" + resolve("app") + "\nconfigurations.libraries.resolve()")
    }

    val flags = arrayOf("--offline", "--isolated-projects", "--max-workers=4")
    runner(*flags, "-PregenerateLocks").build()
    assertThat(reports.resolve("resolutions.txt").readLines())
      .isEqualTo(
        buildList {
          add("buildscript::alpha example:helper -> file:./alpha/repo")
          add("buildscript::beta example:helper -> file:./beta/repo")
          addAll(lockingPluginResolutions)
          add("project::alpha example:app -> file:./alpha/repo")
          add("project::alpha example:parent -> file:./alpha/repo")
          add("project::beta example:app -> file:./beta/repo")
          add("project::beta example:parent -> file:./beta/repo")
        },
      )
    runner(*flags).build()
  }

  @Test
  fun detachedConfigurationUsesTheCurrentRepositoryDescriptor() {
    publish("repo", "tool")
    settings.writeText(settingsPlugin)
    build.writeText(
      """
      def repo = repositories.maven { url = uri('repo') }
      repo.metadataSources { artifact() }
      configurations.detachedConfiguration(dependencies.create('example:tool:1')).resolve()
      tasks.register('resolve')
      """
        .trimIndent(),
    )

    runner("--offline", "-PregenerateLocks").build()
    assertThat(reports.resolve("resolutions.txt").readLines())
      .isEqualTo(lockingPluginResolutions + "project:: example:tool -> file:./repo")
    runner("--offline").build()

    // Restoring the URL before afterEvaluate must not attribute the tool to the original
    // repository.
    val original = lock.readText()
    publish("other", "tool")
    build.writeText(
      """
      def repo = repositories.maven { url = uri('repo') }
      repo.url = uri('other')
      configurations.detachedConfiguration(dependencies.create('example:tool:1')).resolve()
      repo.url = uri('repo')
      tasks.register('resolve')
      """
        .trimIndent(),
    )

    val failure = runner("--offline", "-PregenerateLocks").buildAndFail()
    assertThat(failure.output).contains("changed URL")
    assertThat(lock.readText()).isEqualTo(original)
  }

  @Test
  fun publishedVersionCatalogUsesTheSettingsRepository() {
    val version = root.resolve("catalogs").writePom("sample", "libs", "1", packaging = "toml")
    version.resolve("libs-1.toml").writeText("[versions]\ntool = \"1.0\"")
    version
      .resolve("libs-1.module")
      .writeText(
        """
        {
          "formatVersion": "1.1",
          "component": { "group": "sample", "module": "libs", "version": "1" },
          "variants": [{
            "name": "versionCatalogElements",
            "attributes": { "org.gradle.usage": "version-catalog", "org.gradle.category": "platform" },
            "files": [{ "name": "libs-1.toml", "url": "libs-1.toml" }]
          }]
        }
        """
          .trimIndent(),
      )
    settings.writeText(
      """
      $settingsPlugin
      dependencyResolutionManagement {
        repositories { maven { url = uri("catalogs"); metadataSources { gradleMetadata() } } }
        versionCatalogs { libs { from("sample:libs:1") } }
      }
      """
        .trimIndent(),
    )
    build.writeText("assert libs.versions.tool.get() == '1.0'\ntasks.register('resolve')")

    runner("--offline", "-PregenerateLocks").build()
    assertThat(reports.resolve("resolutions.txt").readLines())
      .isEqualTo(
        listOf("dependencyResolutionManagement sample:libs -> file:./catalogs") +
          lockingPluginResolutions,
      )
    runner("--offline").build()
  }

  @Test
  fun projectRepositoryOverridesSettingsForTheSameModule() {
    publish("shared", "app")
    publish("private", "app")

    settings.writeText(
      """
      $settingsPlugin
      include 'child'
      dependencyResolutionManagement {
        repositories { maven { url = uri('shared') } }
      }
    """
        .trimIndent(),
    )
    build.writeText(resolve("app"))

    val child = root.resolve("child")
    child.mkdir()
    child
      .resolve("build.gradle")
      .writeText(
        "repositories { maven { url = uri('../private') } }\n" + resolve("app"),
      )

    runner("-PregenerateLocks").build()
    val recorded = reports.resolve("resolutions.txt").readText()
    assertThat(recorded).contains("dependencyResolutionManagement example:app -> file:./shared")
    assertThat(recorded).contains("project::child example:app -> file:./private")

    runner("--offline").build()
  }

  @Test
  fun projectPluginFiltersLateRepositoriesAndRejectsUnknownModules() {
    settings.writeText("$pluginManagement\nrootProject.name = 'direct'")

    MavenServer(root).use { server ->
      publish("first", "other")
      publish("second", "lib.one")
      publish("second", "lib.two")

      val repositories =
        """
        $plugin
        afterEvaluate {
          repositories {
            ${server.repository("first")}
            ${server.repository("second")}
          }
        }
      """
          .trimIndent()
      build.writeText(repositories + "\n" + resolve("other", "lib.one", "lib.two"))

      runnerWithoutClasspathFlag("-PregenerateLocks").build()
      assertThat(lock.readText()).contains("MODULE_REGEX\texample\tlib\\.(one|two)")

      // A version upgrade must stay in the same repository even if a higher-priority copy exists.
      publish("unlisted", "lib.one", "2")
      publish("first", "lib.one", "2")
      publish("second", "lib.one", "2")
      server.requests.clear()
      val additional = "repositories { ${server.repository("unlisted")} }"
      build.writeText("$repositories\n$additional\n" + resolve("lib.one", version = "2"))

      runner("--configuration-cache").build()
      assertThat(server.requests).contains("/second/example/lib.one/2/lib.one-2.jar")
      assertThat(server.requests.filterNot { it.startsWith("/second/") }).isEmpty()

      val replay = runner("--configuration-cache").build()
      assertThat(replay.output).contains("Reusing configuration cache.")

      // Gradle must invalidate the cached configuration when the lock file changes.
      val original = lock.readText()
      lock.writeText(original.replace("(one|two)", "two"))
      assertThat(runner("--configuration-cache").buildAndFail().output)
        .contains("example:lib.one:2")
      lock.writeText(original)

      // The dot in the module regex must match a literal dot, even with a real decoy available.
      publish("second", "libXone")
      server.requests.clear()
      build.writeText(repositories + "\n" + resolve("libXone"))
      assertThat(runner().buildAndFail().output).contains("example:libXone:1")
      assertThat(server.requests).isEmpty()
    }
  }

  @Test
  fun changingAnExistingRepositoryUrlCannotTransferItsRules() {
    settings.writeText(settingsPlugin)

    MavenServer(root).use { server ->
      publish("trusted", "lib")
      publish("replacement", "lib")

      val repositories =
        """
        repositories {
          def declared = ${server.repository("trusted")}
          if (providers.gradleProperty('switchEndpoint').isPresent()) {
            declared.url = uri('${server.url("replacement")}')
          }
        }
      """
          .trimIndent()
      build.writeText(repositories + "\n" + resolve("lib"))

      runner("-PregenerateLocks").build()
      val original = lock.readText()

      server.requests.clear()
      val flags =
        arrayOf("-PswitchEndpoint", "--isolated-projects", "--configuration-cache-problems=fail")
      assertThat(runner(*flags).buildAndFail().output).contains("changed URL")

      // Some plugins resolve their inputs while the project is still being configured.
      build.appendText("\nconfigurations.libraries.resolve()")
      assertThat(runner(*flags).buildAndFail().output).contains("changed URL")
      assertThat(runner("-PswitchEndpoint", "-PregenerateLocks").buildAndFail().output)
        .contains("changed URL")
      assertThat(lock.readText()).isEqualTo(original)
      assertThat(server.requests).isEmpty()
    }
  }

  @Test
  fun successfulRegenerationReplacesLockAndFailurePreservesIt() {
    settings.writeText(settingsPlugin)
    val repositories = "repositories { maven { url = uri('local') } }\n"
    publish("local", "old")
    build.writeText(repositories + resolve("old"))
    assertThat(runner().buildAndFail().output).contains("regenerateLocks")

    val flags =
      arrayOf("-PregenerateLocks", "--configuration-cache", "--configuration-cache-problems=fail")
    runner(*flags).build()
    val original = lock.readText()
    assertThat(original).contains("repository\tfile:./local")

    lock.delete()
    runner(*flags).build()
    assertThat(lock.readText()).isEqualTo(original)

    publish("replacement", "new")
    val replacement = "repositories { maven { url = uri('replacement') } }\n" + resolve("new")
    build.writeText(
      replacement +
        "\ntasks.named('resolve') { doLast { throw new GradleException('late failure') } }",
    )
    assertThat(runner(*flags).buildAndFail().output).contains("late failure")
    assertThat(lock.readText()).isEqualTo(original)

    build.writeText(replacement)
    runner(*flags).build()
    assertThat(lock.readText()).contains("repository\tfile:./replacement")
    assertThat(lock.readText().contains("file:./local")).isFalse()
  }

  @Test
  fun existingContentFilterStillRestrictsLockedGroup() {
    settings.writeText(settingsPlugin)

    MavenServer(root).use { server ->
      publish("local", "allowed")
      publish("local", "hidden")

      val repository = server.repository("local", "content { includeModule 'example', 'allowed' }")
      val repositories = "repositories { $repository }\n"
      build.writeText(repositories + resolve("allowed"))

      runner("-PregenerateLocks").build()
      assertThat(lock.readText()).contains("PREFIX\texample")

      server.requests.clear()
      build.writeText(repositories + resolve("hidden"))
      assertThat(runner().buildAndFail().output).contains("example:hidden:1")
      assertThat(server.requests).isEmpty()
    }
  }

  private fun publishToolPlugin(): File {
    publish(
      "plugins",
      "sample.tool.gradle.plugin",
      group = "sample.tool",
      packaging = "pom",
      body = "<dependencies>${dependency("tool")}</dependencies>",
    )
    val implementation = publish("plugins", "tool")

    // A real descriptor can point at a built-in implementation, avoiding a second plugin build.
    JarOutputStream(implementation.resolve("tool-1.jar").outputStream()).use {
      it.putNextEntry(JarEntry("META-INF/gradle-plugins/sample.tool.properties"))
      it.write("implementation-class=org.gradle.api.plugins.BasePlugin\n".toByteArray())
    }

    return implementation
  }

  @Test
  fun rejectsDynamicPluginMarkerRequests() {
    publishToolPlugin()
    root.resolve("plugins/sample/tool/sample.tool.gradle.plugin").writeMavenVersionListing("1")

    settings.writeText(toolSettings)
    build.writeText(
      """
      plugins { id 'sample.tool' version '+' }
      tasks.register('resolve')
      """
        .trimIndent(),
    )

    val failure = runner("-PregenerateLocks", "--offline").buildAndFail()
    assertThat(failure.output).contains("dynamic version")
    assertThat(failure.output).contains("sample.tool:sample.tool.gradle.plugin:+")
    assertThat(lock.exists()).isFalse()
  }

  @Test
  fun includedBuildPluginMarkerStaysInItsOwnLock() {
    publishToolPlugin()
    val included = root.resolve("tools").apply { mkdir() }
    settings.writeText("$toolSettings\nincludeBuild 'tools'")
    build.writeText("tasks.register('resolve')")
    included.resolve("settings.gradle").writeText(toolSettings)
    included.resolve("build.gradle").writeText("plugins { id 'sample.tool' version '1' }")

    runner(":tools:assemble", "--offline", "-PregenerateLocks").build()
    assertThat(reports.resolve("resolutions.txt").readLines()).isEqualTo(lockingPluginResolutions)
    val includedReport =
      included.resolve("build/reports/repository-locking/resolutions.txt").readText()
    assertThat(includedReport).contains("pluginManagement sample.tool:sample.tool.gradle.plugin ->")
    assertThat(includedReport).contains("pluginManagement example:tool ->")
    val filters = included.resolve("build/reports/repository-locking/repositories.gradle.kts")
    assertThat(filters.readText()).contains("exclusiveContent {")

    runner(":tools:assemble", "--offline").build()
  }

  @Test
  fun groovyExportReplaysPluginBuildscriptAndProjectRepositories() {
    publishToolPlugin()
    publish("scripts", "helper")
    val projectRepo = "project \$repo"
    publish(projectRepo, "app")

    settings.writeText(toolSettings)
    val dependency = "dependencies { classpath 'example:helper:1' }"
    val plugins = "plugins { id 'sample.tool' version '1' }"
    build.writeText(
      """
      buildscript {
        repositories { maven { url = uri('scripts') } }
        $dependency
      }
      $plugins
      repositories { maven { url = uri('$projectRepo') } }
    """
        .trimIndent() + "\n" + resolve("app"),
    )

    runner("--offline", "-PregenerateLocks").build()
    val original = lock.readText()
    val kotlin = reports.resolve("repositories.gradle.kts")
    val groovy = reports.resolve("repositories.gradle")
    assertThat(kotlin.isFile).isTrue()

    val generation = runner("--offline", "-PregenerateLocks", "-PgroovyRepositoryFilters").build()
    assertThat(generation.output.lines()).contains("Wrote repository filters to $groovy")
    assertThat(lock.readText()).isEqualTo(original)
    assertThat(kotlin.exists()).isFalse()

    val (settingsBlock, scriptBlock, projectBlock) =
      groovy.readText().split("// build.gradle for project :\n")
    assertThat(settingsBlock).contains("// settings.gradle\n")

    runner("--offline", "-PregenerateLocks", "-PgroovyRepositoryFilters=false").build()
    assertThat(groovy.exists()).isFalse()
    assertThat(kotlin.isFile).isTrue()

    lock.delete()
    settings.writeText(settingsBlock)
    val script = scriptBlock.replace("buildscript {", "buildscript {\n  $dependency")
    val repositories = "$script\n$plugins\n$projectBlock\n"
    build.writeText(repositories + resolve("app"))
    runner("--offline").build()

    // A module outside the observed prefix must still fail in the standalone build.
    publish(projectRepo, "app", group = "unseen")
    build.writeText(repositories + resolve("app").replace("example:", "unseen:"))
    assertThat(runner("--offline").buildAndFail().output).contains("unseen:app:1")
  }

  @Test
  fun contentFiltersCoverProjectPluginsAndBuildscriptDependencies() {
    publishToolPlugin()
    publish("scripts", "helper")
    settings.writeText(
      """
      pluginManagement {
        repositories {
          $pluginRepository
          maven {
            url = uri("plugins")
            if (!providers.gradleProperty("skipPluginFilter").isPresent()) {
              content {
                includeGroup("sample.tool")
                includeModule("example", "tool")
              }
            }
          }
        }
      }
      $plugin
      repositoryLocking { requireContentFilters.set(true) }
      """
        .trimIndent(),
    )
    build.writeText(
      """
      buildscript {
        repositories {
          maven {
            url = uri("scripts")
            if (!providers.gradleProperty("skipScriptFilter").isPresent()) {
              content { includeModule("example", "helper") }
            }
          }
        }
        dependencies { classpath "example:helper:1" }
      }
      plugins { id "sample.tool" version "1" }
      tasks.register("resolve") { dependsOn("assemble") }
      """
        .trimIndent(),
    )

    val flags = arrayOf("--offline", "--isolated-projects", "--configuration-cache-problems=fail")
    runner(*flags).build()
    assertThat(runner(*flags).build().output).contains("Reusing configuration cache.")
    assertThat(runner(*flags, "-PskipPluginFilter").buildAndFail().output)
      .contains("sample.tool.gradle.plugin")
    assertThat(runner(*flags, "-PskipScriptFilter").buildAndFail().output)
      .contains("example:helper:1")
    assertThat(lock.exists()).isFalse()
  }

  @Test
  fun scriptClasspathAndPluginMarkersHaveIndependentScopes() {
    val marker = "sample.tool.gradle.plugin"
    val implementation = publishToolPlugin()
    publish("scripts", "helper")

    settings.writeText(toolSettings)
    build.writeText(
      """
      buildscript {
        repositories { maven { url = uri('scripts') } }
        dependencies { classpath 'example:helper:1' }
      }
      plugins { id 'sample.tool' version '1' }
      tasks.register('resolve') { dependsOn tasks.named('assemble') }
      """
        .trimIndent(),
    )

    runner("-PregenerateLocks").build()
    val recorded = reports.resolve("resolutions.txt").readText()
    assertThat(recorded).contains("pluginManagement sample.tool:$marker -> file:./plugins")
    assertThat(recorded).contains("pluginManagement example:tool -> file:./plugins")
    assertThat(recorded).contains("buildscript:: example:helper -> file:./scripts")

    runner("--offline").build()

    // Gradle appends the plugin repositories to the buildscript's own repositories.
    val kotlin = reports.resolve("repositories.gradle.kts").readText()
    val boundary = "// build.gradle.kts for project :\n"
    settings.delete()
    build.delete()
    root.resolve("settings.gradle.kts").writeText(kotlin.substringBefore(boundary))

    val script =
      kotlin
        .substringAfter(boundary)
        .replace(
          "buildscript {",
          """buildscript { dependencies { classpath("example:helper:1") }""",
        )
    root
      .resolve("build.gradle.kts")
      .writeText(
        script +
          """
          plugins { id("sample.tool") version "1" }
          tasks.register("resolve") { dependsOn("assemble") }
          """
            .trimIndent(),
      )

    runner("--offline").build()

    // The buildscript repository cannot substitute a plugin implementation from the same group.
    implementation.copyRecursively(root.resolve("scripts/example/tool/1"))
    implementation.deleteRecursively()
    assertThat(runner("--offline").buildAndFail().output).contains("example:tool:1")
  }

  @Test
  fun mavenLocalIsPortableAndAdditionalRepositoriesCannotServeUnknownGroups() {
    publish("local", "lib")
    settings.writeText(settingsPlugin)
    val local = "-Dmaven.repo.local=${root.resolve("local")}"
    val repositories =
      "repositories { mavenLocal(); google(); mavenCentral(); gradlePluginPortal() }\n"
    build.writeText(repositories + resolve("lib"))

    val failure = runner("-PregenerateLocks", "--offline", local).buildAndFail()
    assertThat(failure.output).contains("mavenLocal()")
    assertThat(failure.output).contains("project ':'")
    assertThat(failure.output).contains("-PallowMavenLocalForLocking")
    assertThat(lock.exists()).isFalse()

    runner("-PregenerateLocks", "-PallowMavenLocalForLocking", "--offline", local).build()
    val generated = lock.readText()
    assertThat(generated).contains("repository\tmavenLocal")
    assertThat(generated.contains(root.absolutePath)).isFalse()

    runner("--offline", local).build()

    publish("local", "lib", group = "unseen")
    build.writeText(repositories + resolve("lib").replace("example:", "unseen:"))
    assertThat(runner("--offline", local).buildAndFail().output).contains("unseen:lib:1")
  }

  @Test
  fun customMavenLocalRulesStayWithTheirDirectory() {
    for (repo in listOf("vendor", "replacement")) {
      publish(repo, "lib")
    }

    val flags = arrayOf("--offline", "--isolated-projects", "-Dmaven.repo.local=local")
    build.writeText(resolve("lib"))
    // A Gradle property invalidates the cache even if the file watcher misses a settings rewrite.
    settings.writeText(
      """
      $settingsPlugin
      def directory = providers.gradleProperty('localDirectory').getOrElse('vendor')
      dependencyResolutionManagement {
        repositories { mavenLocal { url = uri(directory) } }
      }
      """
        .trimIndent(),
    )

    val failure =
      runner("-PregenerateLocks", "-PallowMavenLocalForLocking=false", *flags).buildAndFail()
    assertThat(failure.output).contains("dependencyResolutionManagement.repositories")
    assertThat(failure.output).contains("-PallowMavenLocalForLocking")

    val regenerate = arrayOf("-PregenerateLocks", "-PallowMavenLocalForLocking=true")
    runner(*regenerate, *flags).build()
    assertThat(lock.readText()).contains("repository\tmavenLocal:file:./vendor")
    runner(*flags).build()
    val kotlin = reports.resolve("repositories.gradle.kts").readText()

    runner(*regenerate, "-PgroovyRepositoryFilters", *flags).build()
    val groovy = reports.resolve("repositories.gradle").readText()

    val replacement = runner(*flags, "-PlocalDirectory=replacement").buildAndFail()
    assertThat(replacement.output).contains("example:lib:1")

    // The default Maven local repository is empty. Both exports must use the vendor directory.
    assertThat(kotlin).contains("mavenLocal {")
    assertThat(groovy).contains("mavenLocal {")

    lock.delete()
    settings.writeText(groovy)
    runner(*flags).build()

    settings.delete()
    root.resolve("settings.gradle.kts").writeText(kotlin)
    runner(*flags).build()
  }

  @Test
  fun unsupportedRepositoriesFailBeforeWriting() {
    settings.writeText(settingsPlugin)
    build.writeText("repositories { flatDir { dirs 'libs' } }\ntasks.register('resolve')")

    assertThat(runner("-PregenerateLocks").buildAndFail().output).contains("Unsupported repository")
    assertThat(lock.exists()).isFalse()
  }

  @Test
  fun rejectsExtraArtifactUrlsAddedAfterRepositoryCreation() {
    settings.writeText(settingsPlugin)
    build.writeText(
      """
      def repo = repositories.maven { url = uri('metadata') }
      repo.artifactUrls(uri('other'))
      tasks.register('resolve')
      """
        .trimIndent(),
    )

    assertThat(runner("-PregenerateLocks").buildAndFail().output)
      .contains("additional artifact URLs")
    assertThat(lock.exists()).isFalse()
  }

  @Test
  fun rejectsCredentialsAndQueryParametersBeforeWritingUrls() {
    settings.writeText(settingsPlugin)

    for (url in
      listOf(
        "https://user:pass@example.com",
        "https://example.com/?token=1",
        "https://example.com/#fragment",
      )) {
      build.writeText("repositories { maven { url = uri('$url') } }\ntasks.register('resolve')")
      val failure = runner("-PregenerateLocks", "--offline").buildAndFail()
      assertThat(failure.output).contains("Remove credentials, queries and fragments")
      assertThat(lock.exists()).isFalse()
    }
  }

  @Test
  fun invalidRegenerationFlagFailsBeforeRecording() {
    settings.writeText(settingsPlugin)
    build.writeText("tasks.register('resolve')")

    assertThat(runner("-PregenerateLocks=invalid").buildAndFail().output)
      .contains("Use -PregenerateLocks without a value")
    assertThat(lock.exists()).isFalse()
  }

  @Test
  fun regenerationRecordsToolsResolvedOnlyWhenStoringTheConfigurationCache() {
    publish("trusted", "compiler")
    settings.writeText(settingsPlugin)

    // Like AGP's AAPT2 collection, this file collection is serialized even when the task never
    // reads it.
    build.writeText(
      """
      repositories { maven { url = uri("trusted") } }
      abstract class OptionalTool extends DefaultTask {
        @Internal abstract ConfigurableFileCollection getCompiler()
        @TaskAction void runTool() { logger.lifecycle("No compilation needed") }
      }
      def tool = configurations.detachedConfiguration(dependencies.create("example:compiler:1"))
      tasks.register("resolve", OptionalTool) { compiler.from(tool) }
      """
        .trimIndent(),
    )

    val flags = arrayOf("--offline", "--configuration-cache", "--configuration-cache-problems=fail")
    runner(*flags, "-PregenerateLocks").build()
    val report = reports.resolve("resolutions.txt")
    assertThat(report.readText()).contains("project:: example:compiler -> file:./trusted")

    runner(*flags).build()
    assertThat(runner(*flags).build().output).contains("Reusing configuration cache.")
  }

  @Test
  fun settingsRecordingUsesTheRootProjectsBuildDirectory() {
    settings.writeText(settingsPlugin)
    verifyRecordingOutputs(settings)
  }

  @Test
  fun projectRecordingUsesTheProjectsBuildDirectory() {
    settings.writeText(pluginManagement)
    build.writeText("$plugin\n")
    verifyRecordingOutputs(build)
  }

  // Both the extension and the output directory are configured after the plugin is applied.
  private fun verifyRecordingOutputs(pluginScript: File) {
    publish("trusted", "app", group = "me.demo")

    val options = "repositoryLocking { additionalExcludedSingleSegmentGroupPrefixes.add('me') }"
    pluginScript.appendText("\n$options\n")

    build.appendText(
      """
      layout.buildDirectory.set(layout.projectDirectory.dir("out"))
      repositories { maven { url = uri("trusted") } }
      """
        .trimIndent() + "\n" + resolveBuild("libraries 'me.demo:app:1'"),
    )

    val generation =
      runner("-PregenerateLocks", "--isolated-projects", "--configuration-cache-problems=fail")
        .build()

    val output = root.resolve("out/reports/repository-locking")
    val report = output.resolve("resolutions.txt")
    val filters = output.resolve("repositories.gradle.kts")
    assertThat(generation.output).contains("repository mappings in $lock")
    assertThat(generation.output).contains("Wrote repository filters to $filters")
    assertThat(generation.output).contains("Wrote resolution report to $report")

    assertThat(report.readText()).contains("me.demo:app")
    assertThat(filters.readText()).contains("includeGroupAndSubgroups(\"me.demo\")")
    assertThat(lock.readLines()).contains("PREFIX\tme.demo")
    assertThat(reports.exists()).isFalse()
  }

  @Test
  fun regenerationSkipsOnlyItsOwnCacheEntry() {
    publish("trusted", "app")
    settings.writeText(settingsPlugin)
    root.resolve("gradle.properties").writeText("org.gradle.isolated-projects=true\n")
    build.writeText("repositories { maven { url = uri('trusted') } }\n" + resolve("app"))

    val normal = arrayOf("--offline", "--configuration-cache-problems=fail")
    val refresh = normal + "-PregenerateLocks"
    runner(*refresh).build()
    val original = lock.readText()

    runner(*normal).build()
    assertThat(runner(*normal).build().output).contains("Reusing configuration cache.")

    // A cached enforcement graph must never skip recording, even on an up-to-date build.
    val report = reports.resolve("resolutions.txt")
    repeat(2) {
      report.delete()
      assertThat(runner(*refresh).build().output).contains("Configuration cache entry discarded")
      assertThat(report.readText()).contains("project:: example:app -> file:./trusted")
    }
    assertThat(lock.readText()).isEqualTo(original)

    runner(*normal).build()
    assertThat(runner(*normal).build().output).contains("Reusing configuration cache.")
  }

  @Test
  fun regenerationPreservesTheLockWhenAllTasksAreExcluded() {
    settings.writeText(settingsPlugin)
    publish("trusted", "app")
    build.writeText("repositories { maven { url = uri('trusted') } }\n" + resolve("app"))

    runner("-PregenerateLocks").build()
    val original = lock.readText()

    for (mode in listOf("--no-configuration-cache", "--isolated-projects")) {
      val failure = runner(mode, "-PregenerateLocks", "-x", "resolve").buildAndFail()
      assertThat(failure.output).contains("No tasks selected")
      assertThat(lock.readText()).isEqualTo(original)
    }
  }

  @Test
  fun cachedBuildRechecksLockContentsWhenSizeAndTimestampStayTheSame() {
    settings.writeText(settingsPlugin)
    publish("trusted", "app")
    build.writeText("repositories { maven { url = uri('trusted') } }\n" + resolve("app"))
    runner("-PregenerateLocks").build()

    // Use an old timestamp so Gradle can cache the fingerprint before the edit.
    val timestamp = FileTime.fromMillis(1_700_000_000_000)
    Files.setLastModifiedTime(lock.toPath(), timestamp)

    val flags = arrayOf("--offline", "--configuration-cache", "--configuration-cache-problems=fail")
    runner(*flags).build()
    assertThat(runner(*flags).build().output).contains("Reusing configuration cache.")

    val original = lock.readText()
    assertThat(original).contains("PREFIX\texample")
    val size = lock.length()
    lock.writeText(original.replace("PREFIX\texample", "PREFIX\tremoved"))
    Files.setLastModifiedTime(lock.toPath(), timestamp)
    assertThat(lock.length()).isEqualTo(size)

    // Force the task to consume the dependency if Gradle reuses the old graph.
    val output = root.resolve("build/libs/app-1.jar")
    Files.delete(output.toPath())
    assertThat(runner(*flags).buildAndFail().output).contains("example:app:1")
    assertThat(output.exists()).isFalse()
  }

  @Test
  fun isolatedProjectPluginsUseIndependentLocks() {
    settings.writeText("$pluginManagement\ninclude 'alpha', 'beta'")
    root
      .resolve("gradle.properties")
      .writeText("org.gradle.isolated-projects=true\norg.gradle.configuration-cache=true\n")

    for (name in listOf("alpha", "beta")) {
      publish("$name/repo", name)
      root
        .resolve("$name/build.gradle")
        .writeText(
          "$plugin\nrepositories { maven { url = uri('repo') } }\n" + resolve(name),
        )
    }

    runnerWithoutClasspathFlag("-PregenerateLocks").build()
    val isolated = arrayOf("--configuration-cache-problems=fail", "--offline")
    runner(*isolated).build()
    assertThat(runner(*isolated).build().output).contains("Reusing configuration cache.")

    val beta = root.resolve("beta/gradle/repositories.lock")
    beta.writeText(beta.readText().replace("PREFIX\texample", "PREFIX\tremoved"))
    assertThat(runner(*isolated).buildAndFail().output).contains("example:beta:1")
  }

  @Test
  fun settingsAndProjectApplicationShareOneRecording() {
    publish("libraries", "lib")
    settings.writeText(settingsPlugin)
    build.writeText("$plugin\nrepositories { maven { url = uri('libraries') } }\n" + resolve("lib"))

    val generation = runner("-PregenerateLocks").build()
    assertThat(generation.output.lines().count { it.contains("repository mappings in") })
      .isEqualTo(1)
    assertThat(reports.resolve("resolutions.txt").readLines())
      .isEqualTo(lockingPluginResolutions + "project:: example:lib -> file:./libraries")

    runner("--offline", "--isolated-projects", "--configuration-cache-problems=fail").build()
  }

  @Test
  fun regenerationClearsFiltersBeforeSettingsPluginAndBuildscriptResolution() {
    publishToolPlugin()
    publish("settings-tools", "helper")
    publish("project-tools", "compiler")
    root
      .resolve("locking.settings.gradle")
      .writeText(
        """
        buildscript {
          repositories { $pluginRepository }
          dependencies { classpath "dev.zacsweers:gradle-repository-locking:$PLUGIN_UNDER_TEST_VERSION" }
        }
        apply plugin: dev.zacsweers.repositorylocking.RepositoryLockingPlugin
        repositoryLocking {
          clearContentFiltersOnRegeneration.set(true)
          requireContentFilters.set(true)
        }
        """
          .trimIndent(),
      )
    settings.writeText(
      """
      pluginManagement {
        settings.apply from: 'locking.settings.gradle'
        repositories {
          maven { url = uri('plugins') }.content { includeGroup('unrelated') }
        }
      }
      buildscript {
        repositories {
          maven { url = uri('settings-tools') }.content { excludeGroup('example') }
        }
        dependencies { classpath 'example:helper:1' }
      }
      plugins { id 'sample.tool' version '1' apply false }
      """
        .trimIndent(),
    )
    build.writeText(
      """
      buildscript {
        repositories {
          maven { url = uri('project-tools') }.content { excludeGroupByRegex('.*') }
        }
        dependencies { classpath 'example:compiler:1' }
      }
      tasks.register('resolve')
      """
        .trimIndent(),
    )

    val flags = arrayOf("--offline", "--isolated-projects", "--configuration-cache-problems=fail")
    runnerWithoutClasspathFlag(*flags, "-PregenerateLocks").build()
    val records = reports.resolve("resolutions.txt").readText()
    assertThat(records).contains("pluginManagement sample.tool:sample.tool.gradle.plugin")
    assertThat(records).contains("settings.buildscript example:helper -> file:./settings-tools")
    assertThat(records).contains("buildscript:: example:compiler -> file:./project-tools")
    assertThat(runner(*flags).buildAndFail().output).contains("sample.tool")
  }

  @Test
  fun checkedInScriptLocksSettingsBeforePluginResolution() {
    val example = File(System.getProperty("settingsScript"))
    val exampleVersion = Regex("""(?<=gradle-repository-locking:)[^"]+""")
    val script = root.resolve("gradle/${example.name}")
    script.parentFile.mkdirs()
    script.writeText(
      example
        .readText()
        .replace("mavenCentral()", pluginRepository)
        .replace(exampleVersion, PLUGIN_UNDER_TEST_VERSION) +
        """

        configure<dev.zacsweers.repositorylocking.RepositoryLockingExtension> {
          additionalExcludedSingleSegmentGroupPrefixes.add("sample")
          requireContentFilters.set(providers.gradleProperty("filtersOnly").isPresent)
        }
        """
          .trimIndent(),
    )

    val marker = "sample.tool.gradle.plugin"
    publish(
      "plugins",
      marker,
      group = "sample.tool",
      packaging = "pom",
      body = "<dependencies>${dependency("tool")}</dependencies>",
    )
    publish("plugins", "tool")
    publish("scripts", "helper")
    publish("libraries", "lib")
    build.writeText(resolve("lib"))

    MavenServer(root).use { server ->
      root
        .resolve("settings.gradle.kts")
        .writeText(
          """
        pluginManagement {
          settings.apply(from = "gradle/repository-locking.settings.gradle.kts")
          repositories {
            val plugins = maven { url = uri("plugins") }
            if (providers.gradleProperty("switchPluginEndpoint").isPresent) {
              plugins.url = uri("${server.url("otherPlugins")}")
            }
          }
        }
        buildscript {
          repositories {
            val scripts = maven { url = uri("scripts") }
            if (providers.gradleProperty("switchEndpoint").isPresent) {
              scripts.url = uri("${server.url("replacement")}")
            }
          }
          dependencies { classpath("example:helper:1") }
        }
        plugins { id("sample.tool") version "1" apply false }
        dependencyResolutionManagement { repositories { maven { url = uri("libraries") } } }
      """
            .trimIndent(),
        )

      fun runBuild(vararg args: String): GradleRunner =
        runnerWithoutClasspathFlag(
          "--isolated-projects",
          "--configuration-cache-problems=fail",
          *args,
        )

      runBuild("-PregenerateLocks").build()
      val report = reports.resolve("resolutions.txt").readText()
      assertThat(report).contains("pluginManagement sample.tool:$marker -> file:./plugins")
      assertThat(report).contains("pluginManagement example:tool -> file:./plugins")
      assertThat(report).contains("settings.buildscript example:helper -> file:./scripts")
      assertThat(report).contains("dependencyResolutionManagement example:lib -> file:./libraries")
      assertThat(lock.readText()).contains("PREFIX\tsample.tool")

      runBuild().build()
      assertThat(runBuild().build().output).contains("Reusing configuration cache.")

      publish("replacement", "helper")
      assertThat(runBuild("-PswitchEndpoint").buildAndFail().output).contains("changed URL")

      root.resolve("plugins").copyRecursively(root.resolve("otherPlugins"))
      assertThat(runBuild("-PswitchPluginEndpoint").buildAndFail().output).contains("changed URL")
      assertThat(server.requests).isEmpty()

      lock.writeText(lock.readText().replace("sample.tool", "removed"))
      assertThat(runBuild().buildAndFail().output).contains("sample.tool")

      // The plugin marker itself must be filtered before Gradle copies the repositories.
      lock.delete()
      assertThat(runBuild("-PfiltersOnly").buildAndFail().output).contains("sample.tool")
    }
  }

  @Test
  fun replayKotlinExportWithoutPlugin() {
    publish("one", "core")
    val modules = arrayOf("lib.one-jvm", "lib.one-js", "lib.two-jvm", "lib.two-js", "lib.three-jvm")
    for (module in modules) {
      publish("two", module)
    }

    settings.writeText(
      """
      $settingsPlugin
      dependencyResolutionManagement {
        repositories {
          maven { url = uri('one') }
          maven { url = uri('two') }
        }
      }
    """
        .trimIndent(),
    )

    val observed = resolve("core", *modules)
    build.writeText(observed)
    runner("-PregenerateLocks").build()

    // Only the first two libraries were observed on both targets.
    publish("two", "lib.three-js")

    fun verifyTargets() {
      build.writeText(observed)
      runner("--offline").build()

      build.writeText(resolve("lib.three-js"))
      assertThat(runner("--offline").buildAndFail().output).contains("example:lib.three-js:1")
    }

    verifyTargets()

    settings.delete()
    lock.delete()
    val exported = reports.resolve("repositories.gradle.kts")
    assertThat(exported.readText()).contains("includeModuleByRegex")
    exported.copyTo(root.resolve("settings.gradle.kts"))
    verifyTargets()

    // Replay must restrict resolution too. Only the wrong repository has version 2.
    publish("one", "lib.one-jvm", "2")
    build.writeText(resolve("lib.one-jvm", version = "2"))
    assertThat(runner("--offline").buildAndFail().output).contains("example:lib.one-jvm:2")
  }

  private fun resolve(vararg modules: String, version: String = "1"): String =
    resolveBuild(modules.joinToString("; ") { "libraries 'example:$it:$version'" })

  private fun coordinates(module: String, version: String? = "1"): String =
    mavenCoordinates("example", module, version)

  private fun dependency(module: String, version: String? = "1"): String =
    "<dependency>${coordinates(module, version)}</dependency>"

  /** Publishes a Maven module and returns its version directory. */
  private fun publish(
    repository: String,
    module: String,
    version: String = "1",
    group: String = "example",
    packaging: String = "jar",
    parent: String = "",
    body: String = "",
  ): File {
    val dir = root.resolve(repository).writePom(group, module, version, packaging, parent, body)
    if (packaging == "jar") {
      dir.resolve("$module-$version.jar").writeEmptyJar()
    }

    return dir
  }
}
