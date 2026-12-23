# Gradle Repository Locking

Gradle can check several Maven repositories before it finds a dependency. Each extra request takes time and can reveal the names of private dependencies to public repositories.

This plugin records where Gradle found each dependency and plugin. Run it once to generate repository filters you can paste into your build.

## Quickstart

Add the plugin to `settings.gradle.kts` or `settings.gradle`. It requires Gradle 9.7+ and JDK 17+.

```kotlin
plugins {
  id("dev.zacsweers.repository-locking") version "0.1.0"
}
```

### Run your build

Run all the tasks you want to cover in one command. Each successful run with `-PregenerateLocks` replaces the previous rules using only the dependencies Gradle resolved in that run.

```sh
./gradlew build -PregenerateLocks -Dorg.gradle.incubating.reset-buildscript-classpath.disabled=true
```

For Groovy, add `-PgroovyRepositoryFilters`.

### Copy the filters

1. Open `build/reports/repository-locking/repositories.gradle.kts` (or `build/reports/repository-locking/repositories.gradle` for Groovy).
    - These are printed at the end of the build for you.
2. In each file named in the comments, paste the generated `exclusiveContent` and `content` blocks in place of the existing repository declarations. Keep your credentials and metadata settings.
3. Remove the plugin and delete `gradle/repositories.lock`.
4. Run the same tasks without the generation flags (`./gradlew build` in this example). If the build passes, commit the updated settings and build files.

Gradle applies the filters on its own. For ongoing enforcement, you can keep the plugin and [require a matching filter](#require-a-matching-filter) or [enforce repository rules with a lockfile](#enforce-repository-rules-with-a-lockfile).

## Example filters

The report at `build/reports/repository-locking/resolutions.txt` lists the repository that supplied each `group:module`. Suppose your build resolves these five dependencies.

| Repository | Dependencies |
| --- | --- |
| `google()` | `androidx.core:core-ktx`, `com.google.android.gms:play-services-base` |
| `mavenCentral()` | `com.google.code.gson:gson`, `com.google.guava:guava`, `com.squareup.retrofit2:retrofit` |

Both repositories supply groups under `com.google`. Gradle checks Google Maven for `com.google.android` and Maven Central for `com.google.code` and `com.google.guava`. Each rule includes the group's subgroups. The generated block works in both Kotlin and Groovy.

```kotlin
dependencyResolutionManagement {
  repositories {
    exclusiveContent {
      forRepository { google() }
      filter {
        includeGroupAndSubgroups("androidx")
        includeGroupAndSubgroups("com.google.android")
      }
    }
    exclusiveContent {
      forRepository { mavenCentral() }
      filter {
        includeGroupAndSubgroups("com.google.code")
        includeGroupAndSubgroups("com.google.guava")
        includeGroupAndSubgroups("com.squareup")
      }
    }
  }
}
```

## Maintain generated filters

### Keep an unused repository

Emulator.wtf checks for its Maven repository during configuration, even when your tasks use nothing from it. Add its URL to `keepRepositories` to keep the declaration in the generated script.

```kotlin
repositoryLocking {
  keepRepositories.add("https://maven.emulator.wtf/releases/")
}
```

You can also use a built-in name like `"google"`. The script keeps an unused repository where you declared it and blocks all lookups there. The lockfile and report list only the repositories that supplied dependencies.

### Require a matching filter

If someone adds an unfiltered repository, Gradle can use it for dependencies outside your `exclusiveContent` blocks. To prevent this, keep the plugin and add this block immediately after `plugins`.

```kotlin
repositoryLocking {
  requireContentFilters.set(true)
}
```

Gradle checks a repository only if an include rule in `content` or `exclusiveContent` matches the dependency. A repository with only exclusions gets no requests. Cover transitive dependencies too. In `pluginManagement`, include both plugin markers and their implementations.

If you already have filters, you can skip generation. In this mode, normal builds ignore `gradle/repositories.lock`, so you can delete it. Running `-PregenerateLocks` still writes both the filters and the lockfile.

### Update generated filters

Reapply the plugin if you removed it. Gradle still uses your existing filters during regeneration. If they block a new dependency, you can temporarily clear them during `-PregenerateLocks`.

```kotlin
repositoryLocking {
  clearContentFiltersOnRegeneration.set(true)
}
```

**This clears handwritten filters too.** Gradle may send private dependency names to public repositories during regeneration. Normal builds still use your filters.

With this option enabled, the generated script keeps unused repositories but blocks lookups there. If an older script omitted a repository, add it back once. [Regenerate the filters](#run-your-build) and replace the old blocks with the new ones.

If a filter blocks a settings plugin, Gradle fails before it can apply this plugin. Enable the option in the [early settings script](examples/gradle/repository-locking.settings.gradle.kts) and apply it at the start of `pluginManagement` to clear filters before Gradle resolves settings plugins.

## Enforce repository rules with a lockfile

A lockfile lets you review changes to where Gradle looks for dependencies. For example, if someone changes a Maven repository URL, its `content` filter still matches. The plugin blocks requests to the new URL until you update the lockfile.

The plugin enforces the lockfile by default. Keep the plugin and your original repository declarations. Leave `requireContentFilters` off. [Run your build with `-PregenerateLocks`](#run-your-build) and review `gradle/repositories.lock`. The five dependencies above produce these rules.

```text
# repository-locks v1
scope	dependencyResolutionManagement
repository	google
PREFIX	androidx
PREFIX	com.google.android
repository	mavenCentral
PREFIX	com.google.code
PREFIX	com.google.guava
PREFIX	com.squareup
```

Gradle can now resolve a new `androidx.room` dependency only from Google Maven. A dependency from `org.jetbrains.kotlinx` fails to resolve even if you add a repository that hosts it.

Run the same tasks without `-PregenerateLocks` to verify the lockfile.

```sh
./gradlew build
```

Commit `gradle/repositories.lock` with your build changes. If you applied the plugin through the settings script, commit that script too.

### Update the lockfile

The lockfile omits versions. You can upgrade dependencies without changing the lockfile as long as the rules still cover all direct and transitive dependencies.

To allow a new group or change repositories, [rerun all your tasks with `-PregenerateLocks`](#run-your-build). Check `git diff -- gradle/repositories.lock` for unexpected repositories, broader prefixes, or missing rules. Run the same tasks without the regeneration flags before committing.

## Generation options

### Where to apply the plugin

In settings, the plugin records settings and project plugins, buildscript dependencies, and dependencies resolved through `dependencyResolutionManagement` or project repositories. It cannot track a separate `buildscript` block in a script loaded with `apply(from = ...)`.

To cover just one project's repositories, put the `plugins` block in that project's build script.

<details>
<summary>Enforce or clear filters before Gradle resolves settings plugins</summary>

Gradle resolves settings plugins before it applies them. The settings `plugins` block lets you record those lookups. To enforce a lockfile, require matching filters, or clear filters for those lookups, load the plugin earlier with a script.

Save [this script](examples/gradle/repository-locking.settings.gradle.kts) as `gradle/repository-locking.settings.gradle.kts`.

```kotlin
buildscript {
  repositories { mavenCentral() }
  dependencies {
    classpath("dev.zacsweers:gradle-repository-locking:0.1.0")
  }
}

apply<dev.zacsweers.repositorylocking.RepositoryLockingPlugin>()
```

In `settings.gradle.kts`, apply the script at the start of `pluginManagement`.

```kotlin
pluginManagement {
  settings.apply(from = "gradle/repository-locking.settings.gradle.kts")
}
```

</details>

### Settings plugin classpath

Gradle normally forgets where it found settings plugins and their dependencies before it applies them. If you use the settings `plugins` block, `-PregenerateLocks` requires the system property in the [quickstart](#run-your-build) to keep those results. Normal builds, the early settings script, and project-only builds do not need it.

To run just `./gradlew build -PregenerateLocks`, set the property at the start of `pluginManagement` in `settings.gradle.kts`. Setting it after `plugins` is too late.

```kotlin
pluginManagement {
  val regenerate = providers.gradleProperty("regenerateLocks").orNull
  if (regenerate == "" || regenerate == "true") {
    System.setProperty("org.gradle.incubating.reset-buildscript-classpath.disabled", "true")
  }
}
```

You can also set `systemProp.org.gradle.incubating.reset-buildscript-classpath.disabled=true` in the root `gradle.properties` to keep the results on every build.

### Repository order and versions

If you declare both `mavenCentral()` and `gradlePluginPortal()` in a `repositories` block, put Maven Central first. Gradle reports the Plugin Portal as the source even when it redirects a request to Maven Central. To avoid recording the wrong repository, `-PregenerateLocks` fails if the portal comes first.

Regeneration also fails if you declare `mavenLocal()`, even with a content filter or custom URL. A local copy can make the generated rules require that dependency from Maven Local on every machine. To allow Maven Local, pass `-PallowMavenLocalForLocking` and review the local entries in `build/reports/repository-locking/resolutions.txt`.

Regeneration rejects dynamic versions such as `1.+`, `2.*`, `[1,3)`, and `latest.release`. You can use fixed prereleases and snapshots such as `1.0-rc1` and `1.0-SNAPSHOT`.

### Gradle compatibility

Use the same configuration cache settings you use for normal builds. With the cache enabled, the plugin also records tools Gradle resolves while saving the task graph, such as Android's AAPT2. Gradle discards the cache entry for that run. You can leave Isolated Projects enabled.

CI covers Gradle 9.7 through 9.9. On newer versions, set `repositoryLocking.suppressGradleVersionWarning=true` in `gradle.properties` to silence the compatibility warning.

## How the plugin chooses rules

The plugin chooses the shortest group prefix that points to one repository in your build. If repositories share a prefix, it lists the subgroups, exact groups, or individual modules separately. It uses short regexes for related names, such as platform variants of a library.

Suppose an internal repository supplies patched `kotlinx-coroutines` libraries and Maven Central supplies `kotlinx-serialization-json-jvm`. Both use the `org.jetbrains.kotlinx` group. If Gradle resolves `core` and `test` for both JS and JVM, one rule covers all four coroutines modules.

```text
MODULE_REGEX	org\.jetbrains\.kotlinx	kotlinx-coroutines-(core|test)-(js|jvm)
```

If Gradle resolves `test` only for JVM, the pattern becomes `kotlinx-coroutines-(core-(js|jvm)|test-jvm)`. It excludes `kotlinx-coroutines-test-js`.

### Narrow a group prefix

The plugin never uses `app`, `co`, `com`, `dev`, `eu`, `io`, `net`, or `org` alone as a prefix. For example, `app.cash.sqldelight` can produce a rule for `app.cash`. To require a more specific prefix for `me` too, add this block where you applied the plugin and regenerate.

```kotlin
repositoryLocking {
  additionalExcludedSingleSegmentGroupPrefixes.add("me")
}
```

If you use the settings script, put this block at the end of `gradle/repository-locking.settings.gradle.kts` instead.

```kotlin
configure<dev.zacsweers.repositorylocking.RepositoryLockingExtension> {
  additionalExcludedSingleSegmentGroupPrefixes.add("me")
}
```
