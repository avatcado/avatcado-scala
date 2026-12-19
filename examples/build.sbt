ThisBuild / scalaVersion := "3.3.8"
ThisBuild / crossScalaVersions := Seq("3.3.8", "3.8.4")
ThisBuild / Compile / run / fork := true
ThisBuild / scalacOptions ++= Seq("-release:17", "-deprecation", "-unchecked", "-feature", "-Werror")
ThisBuild / resolvers += sys.env.get("AVATCADO_CANDIDATE_REPOSITORY").map { path =>
  "Avatcado local candidates" at file(path).toURI.toString
}.getOrElse("Avatcado" at "https://www.avatcado.com/maven")

val client = "com.avatcado" %% "avatcado-scala" % "0.1.0"
lazy val checkout = project.in(file("checkout"))
  .settings(libraryDependencies += client)
lazy val effects = project.in(file("effects"))
  .settings(libraryDependencies ++= Seq(client, "org.typelevel" %% "cats-effect" % "3.7.0"))
lazy val examples = project.in(file(".")).aggregate(checkout, effects)
  .settings(publish / skip := true)
