addSbtPlugin("org.portable-scala" % "sbt-scalajs-crossproject" % "1.4.0")
addSbtPlugin("org.portable-scala" % "sbt-scala-native-crossproject" % "1.4.0")
// SCALA_NATIVE_NIGHTLY=1 builds against a Scala Native nightly instead of the release, for the bench, to compare the
// release with what is to come (io-bench/README.md). Nothing needs it: the tests and the bench build with the release.
val scalaNativeNightly = sys.env.get("SCALA_NATIVE_NIGHTLY").contains("1")
resolvers ++= (if (scalaNativeNightly) Seq(Resolver.sonatypeCentralSnapshots) else Nil)
addSbtPlugin(
  "org.scala-native" % "sbt-scala-native" % (if (scalaNativeNightly) "0.5.14-20261207-f155e33-SNAPSHOT" else "0.5.13")
)
addSbtPlugin("org.scala-js" % "sbt-scalajs" % "1.23.0")
addSbtPlugin("org.scalameta" % "sbt-scalafmt" % "2.6.2")
addSbtPlugin("com.github.sbt" % "sbt-ci-release" % "1.12.1")
