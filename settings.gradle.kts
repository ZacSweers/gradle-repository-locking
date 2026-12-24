pluginManagement {
  repositories {
    exclusiveContent {
      forRepository { mavenCentral() }
      filter {
        includeGroupByRegex(
          "com\\.(autonomousapps|fasterxml|github|google|squareup|vanniktech)(\\..*)?",
        )
        includeGroupAndSubgroups("dev.zacsweers")
        includeGroupByRegex("org\\.(codehaus|jetbrains|jspecify|junit|slf4j|sonatype)(\\..*)?")
      }
    }
  }
}

dependencyResolutionManagement {
  repositories {
    exclusiveContent {
      forRepository { mavenCentral() }
      filter {
        includeGroupByRegex("com\\.(autonomousapps|fasterxml|willowtreeapps)(\\..*)?")
        includeGroupAndSubgroups("io.netty")
        includeGroupByRegex(
          "org\\.(apiguardian|codehaus|freemarker|jetbrains|jsoup|junit|opentest4j|sonatype)(\\..*)?",
        )
      }
    }
  }
}

rootProject.name = "gradle-repository-locking"
