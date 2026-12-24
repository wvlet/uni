addSbtPlugin("com.github.sbt" % "sbt-pgp"      % "2.4.0")
addSbtPlugin("com.github.sbt" % "sbt-dynver"   % "5.2.0")
addSbtPlugin("org.scalameta"  % "sbt-scalafmt" % "2.6.2")

libraryDependencies += "org.scala-sbt" %% "scripted-plugin" % sbtVersion.value

// Compile sbt-uni-javadoc (minimizePluginJavadoc) from source instead of using its release: this build
// makes the plugin, so a change to it takes effect here right away.
Compile / unmanagedSourceDirectories +=
  baseDirectory.value.getParentFile / "sbt-uni-javadoc" / "src" / "main" / "scala"
