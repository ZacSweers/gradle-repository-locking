pluginManagement {
  repositories {
    exclusiveContent {
      forRepository { mavenCentral() }
      filter {
        includeGroupAndSubgroups("com.autonomousapps")
        includeGroupAndSubgroups("com.fasterxml")
        includeGroupAndSubgroups("com.github")
        includeGroupAndSubgroups("com.google")
        includeGroupAndSubgroups("com.squareup")
        includeGroupAndSubgroups("com.vanniktech")
        includeGroupAndSubgroups("dev.zacsweers")
        includeGroupAndSubgroups("org.codehaus")
        includeGroupAndSubgroups("org.jetbrains")
        includeGroupAndSubgroups("org.jspecify")
        includeGroupAndSubgroups("org.junit")
        includeGroupAndSubgroups("org.slf4j")
        includeGroupAndSubgroups("org.sonatype")
      }
    }
  }
}

dependencyResolutionManagement {
  repositories {
    exclusiveContent {
      forRepository { mavenCentral() }
      filter {
        includeGroupAndSubgroups("com.autonomousapps")
        includeGroupAndSubgroups("com.fasterxml")
        includeGroupAndSubgroups("com.willowtreeapps")
        includeGroupAndSubgroups("io.netty")
        includeGroupAndSubgroups("org.apiguardian")
        includeGroupAndSubgroups("org.codehaus")
        includeGroupAndSubgroups("org.freemarker")
        includeGroupAndSubgroups("org.jetbrains")
        includeGroupAndSubgroups("org.jsoup")
        includeGroupAndSubgroups("org.junit")
        includeGroupAndSubgroups("org.opentest4j")
        includeGroupAndSubgroups("org.sonatype")
      }
    }
  }
}

rootProject.name = "gradle-repository-locking"
