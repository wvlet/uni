# Test uniUiCss with a real Scala.js and Vite app

## Goals

- A change that breaks the documented way to load `uni-ui.css` fails in CI.

## Background

- The only test of `uniUiCss` copies a stand-in stylesheet in a JVM project. It doesn't show that the uni jar for Scala.js has the file, or that Vite can bundle it.

## Design

- Lane: Express, tests only.
- A new scripted test links a small Scala.js app that shows a uni-ui button, bundles it with Vite, and checks that both the stylesheet and the app are in the bundle.
- The CI job now also publishes uni for Scala.js locally. Vite is pinned by a lock file.

## Alternatives and Why Not?

- Start the build from Vite with its Scala.js plugin, as the docs show: it starts a second sbt inside the scripted test, which is slow and adds nothing about the stylesheet.
