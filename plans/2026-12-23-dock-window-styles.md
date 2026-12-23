# Carry late stylesheets into detached Dock windows

## Goals

- A panel in its own window keeps looking like the page when the page's stylesheets change after the window opened.

## Background

- `Dock` copied the page's `<style>` and `<link rel=stylesheet>` elements once, when the window opened.
- A module loaded on demand adds its sheet later, and Vite's hot reload edits or replaces a `<style>`. Neither reached the window.

## Design

- Lane: Express. It fixes a known limitation and changes no API.
- The Dock watches the page's `<head>` and mirrors its sheets into the window, in page order, since order decides which rule wins.
- A sheet that didn't change keeps its element, so the window doesn't load it again or flash unstyled.
- The watch stops when the window closes.

## Alternatives and Why Not?

- Copy every sheet again on each change: simpler, but each linked sheet loads again and the window flashes.
- Follow `insertRule` and adopted stylesheets too: the browser reports no event for them, so it would take polling.
