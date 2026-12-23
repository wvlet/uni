import org.scalajs.linker.interface.ModuleKind

// The versions are passed by sbt-uni's scriptedLaunchOpts
lazy val app = project
  .in(file("app"))
  .enablePlugins(ScalaJSPlugin, UniPlugin)
  .settings(
    scalaVersion := sys.props("scala.version"),
    libraryDependencies += "org.wvlet.uni" %% "uni" % sys.props("uni.version"),
    scalaJSUseMainModuleInitializer := true,
    scalaJSLinkerConfig ~= {
      _.withModuleKind(ModuleKind.ESModule)
    },
    // The path that web/main.js imports
    Compile / fullLinkJS / scalaJSLinkerOutputDirectory := baseDirectory.value / "web" / "scala",
    uniUiCssFile := baseDirectory.value / "web" / "uni-ui.css"
  )
