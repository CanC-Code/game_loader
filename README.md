# Game Loader

A native Android multi-runtime game loader and micro-IDE built with Kotlin, Chaquopy (Python 3.11), and WebView.

## Features
- **Multi-Runtime:** Run Python (`.py`) scripts in the background via Chaquopy and HTML5/JS (`.html`, `.htm`, `.js`) games inside an embedded WebView.
- **Python ↔ JS Hybrid Bridge:** Call Python logic from WebView games via `window.GameBridge.send(json)` and receive JSON replies in `window.onPyMessage(res)`.
- **Starter Templates:** One-tap generator in the navigation drawer for a Python CLI script, a 3-layer stacked `<canvas>` game, and a Python/JS hybrid bridge demo.
- **Built-in Code Editor & REPL:** Switch between Play and Edit modes, save to internal storage or a custom SAF folder, and run quick Python expressions from the console bar.
- **Modern Dark UI:** Navigation drawer, fullscreen toggle, language badges, clear/stop console controls, and card-level delete/edit/play actions.

## CI Build
Built automatically on push to `main` via `.github/workflows/android_build.yml` (`PythonGameLoader-Debug-APK`).
