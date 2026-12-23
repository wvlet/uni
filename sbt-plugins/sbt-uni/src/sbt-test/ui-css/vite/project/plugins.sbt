def required(name: String): String = sys
  .props
  .getOrElse(name, sys.error(s"The system property '${name}' is not defined. Run sbtUni/scripted"))

addSbtPlugin("org.wvlet.uni" % "sbt-uni"     % required("plugin.version"))
addSbtPlugin("org.scala-js"  % "sbt-scalajs" % required("scalajs.version"))
