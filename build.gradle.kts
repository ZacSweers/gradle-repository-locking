import org.gradle.api.publish.maven.tasks.GenerateMavenPom
import org.jetbrains.kotlin.gradle.dsl.KotlinVersion

plugins {
  alias(libs.plugins.kotlin.jvm)
  `java-gradle-plugin`
  alias(libs.plugins.dependency.analysis)
  alias(libs.plugins.dokka)
  alias(libs.plugins.maven.publish)
  alias(libs.plugins.testkit)
}

// TestKit reuses the plugin publication when its coordinates match the project.
group = providers.gradleProperty("GROUP").get()

version = providers.gradleProperty("VERSION_NAME").get()

mavenPublishing { publishToMavenCentral(automaticRelease = true) }

java {
  sourceCompatibility = JavaVersion.VERSION_17
  targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
  explicitApi()
  compilerOptions {
    // Gradle 9.7 through 9.9 use Kotlin 2.2 for the Kotlin DSL.
    languageVersion.set(KotlinVersion.KOTLIN_2_2)
    apiVersion.set(KotlinVersion.KOTLIN_2_2)
    jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
  }
}

gradlePlugin {
  website = providers.gradleProperty("POM_URL")
  vcsUrl = providers.gradleProperty("POM_SCM_URL")

  plugins {
    register("repositoryLocking") {
      id = "dev.zacsweers.repository-locking"
      displayName = providers.gradleProperty("POM_NAME").get()
      description = providers.gradleProperty("POM_DESCRIPTION").get()
      implementationClass = "dev.zacsweers.repositorylocking.RepositoryLockingPlugin"
    }
  }
}

dokka {
  dokkaSourceSets.configureEach {
    sourceLink {
      localDirectory.set(layout.projectDirectory.dir("src"))
      remoteUrl(providers.gradleProperty("POM_SCM_URL").map { it + "tree/main/src" })
      remoteLineSuffix.set("#L")
    }
  }
}

configurations.functionalTestImplementation { extendsFrom(configurations.testImplementation.get()) }

configurations.functionalTestRuntimeOnly { extendsFrom(configurations.testRuntimeOnly.get()) }

dependencies {
  compileOnly(libs.kotlin.stdlib)
  testImplementation(libs.kotlin.test)
  testImplementation(libs.assertk)
  testImplementation(platform(libs.junit.bom))
  testRuntimeOnly(libs.junit.engine)
  testRuntimeOnly(libs.junit.launcher)
  functionalTestImplementation(libs.testkit.support)
}

tasks.withType<Test>().configureEach { useJUnitPlatform() }

tasks.named<Test>("functionalTest") {
  // Maven gives snapshot files a new timestamp on every publication.
  inputs.files(
    tasks.jar,
    tasks.withType<GenerateMavenPom>(),
    tasks.named("generateMetadataFileForPluginMavenPublication"),
  )

  val settingsScript =
    layout.projectDirectory.file("examples/gradle/repository-locking.settings.gradle.kts")
  inputs.file(settingsScript)
  systemProperty("settingsScript", settingsScript.asFile)
  providers
    .gradleProperty("testGradleVersion")
    .filter { it.isNotBlank() }
    .orNull
    ?.let {
      systemProperty("testGradleVersion", it)
    }
}
