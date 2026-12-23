package dev.zacsweers.repositorylocking

import java.io.File
import java.util.jar.JarOutputStream

/** A null [version] omits the version element for dependencies managed by a BOM. */
internal fun mavenCoordinates(group: String, module: String, version: String?): String =
  "<groupId>$group</groupId><artifactId>$module</artifactId>" +
    version?.let { "<version>$it</version>" }.orEmpty()

/** Writes the POM and returns the version directory for any additional artifacts. */
internal fun File.writePom(
  group: String,
  module: String,
  version: String,
  packaging: String? = null,
  parent: String = "",
  body: String = "",
): File {
  val versionDir = resolve("${group.replace('.', '/')}/$module/$version")
  versionDir.mkdirs()

  versionDir
    .resolve("$module-$version.pom")
    .writeText(
      """
    <project>
      <modelVersion>4.0.0</modelVersion>
      $parent
      ${mavenCoordinates(group, module, version)}
      ${packaging?.let { "<packaging>$it</packaging>" }.orEmpty()}
      $body
    </project>
  """
        .trimIndent(),
    )

  return versionDir
}

internal fun File.writeGradleMetadata(group: String, module: String, version: String) {
  writeText(
    """
    {
      "formatVersion": "1.1",
      "component": { "group": "$group", "module": "$module", "version": "$version" },
      "variants": [{
        "name": "runtime",
        "attributes": { "org.gradle.usage": "java-runtime" },
        "files": [{ "name": "$module-$version.jar", "url": "$module-$version.jar" }]
      }]
    }
  """
      .trimIndent(),
  )
}

internal fun File.writeEmptyJar() {
  JarOutputStream(outputStream()).close()
}

// Gradle needs a version listing for dynamic requests even in a local Maven repository.
internal fun File.writeMavenVersionListing(version: String) {
  resolve("maven-metadata.xml")
    .writeText(
      """
    <metadata>
      <versioning><versions><version>$version</version></versions></versioning>
    </metadata>
  """
        .trimIndent(),
    )
}
