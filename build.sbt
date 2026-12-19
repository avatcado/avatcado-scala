ThisBuild / organization := "com.avatcado"
ThisBuild / scalaVersion := "3.3.8"
ThisBuild / version := "0.1.0"
ThisBuild / homepage := Some(url("https://github.com/avatcado/avatcado-scala"))
ThisBuild / licenses := List("MIT" -> url("https://opensource.org/licenses/MIT"))
ThisBuild / scmInfo := Some(ScmInfo(
  url("https://github.com/avatcado/avatcado-scala"),
  "scm:git:https://github.com/avatcado/avatcado-scala.git",
  Some("scm:git:ssh://git@github.com/avatcado/avatcado-scala.git")
))
ThisBuild / developers := List(Developer("avatcado", "Remco de Jongh", "", url("https://www.avatcado.com")))
ThisBuild / pomIncludeRepository := (_ => false)
ThisBuild / publishMavenStyle := true

name := "avatcado-scala"
description := "Official Avatcado Scala client for VAT, GST, EORI, rates and signed webhooks"

val coreVersion = "0.1.0"
resolvers += sys.env.get("AVATCADO_CORE_REPOSITORY").map { path =>
  "Avatcado local core" at file(path).toURI.toString
}.getOrElse("Avatcado" at "https://www.avatcado.com/maven")
libraryDependencies ++= Seq(
  "com.avatcado" % "avatcado-jvm-core" % coreVersion,
  "org.scalameta" %% "munit" % "1.3.6" % Test
)

scalacOptions ++= Seq("-release:17", "-deprecation", "-unchecked", "-feature", "-Werror")
Compile / packageBin / mappings += baseDirectory.value / "LICENSE" -> "META-INF/LICENSE"
Test / publishArtifact := false
Test / packageBin / mappings ~= (_.filter(_._2.startsWith("com/avatcado/scalasdk/GatewayCheck")))

lazy val gatewayClasspath = taskKey[File]("Write isolated runner dependencies without test libraries")
gatewayClasspath := {
  val output = target.value / "runtime-classpath.txt"
  val artifacts = (Compile / externalDependencyClasspath).value.files ++ Seq(
    (Compile / packageBin).value,
    (Test / packageBin).value
  )
  IO.writeLines(output, artifacts.map(_.getAbsolutePath))
  output
}
