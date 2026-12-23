buildscript {
  repositories { mavenCentral() }
  dependencies {
    classpath("dev.zacsweers:gradle-repository-locking:0.1.0")
  }
}

apply<dev.zacsweers.repositorylocking.RepositoryLockingPlugin>()
