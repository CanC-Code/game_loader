# Game Loader

A native Android multi-runtime game loader and micro-IDE built with Kotlin,
Chaquopy (Python 3.11), LuaJ, PicoC (C via JNI), and WebView.

## Features
- **Multi-Runtime:** Run Python (`.py`) scripts via Chaquopy, Lua (`.lua`)
  scripts via LuaJ, C (`.c`) via PicoC, and HTML5/JS (`.html`, `.htm`, `.js`)
  games inside an embedded WebView with a native GLES3 surface behind it.
- **Hybrid Bridge:** Call Python/native logic from WebView games via
  `window.GameBridge.send(json)` and receive JSON replies in
  `window.onPyMessage(res)`. Bridge actions cover KV storage, device controls,
  asset listing, scene switching, Lua/C evaluation, and GL mesh/shader/state
  control.
- **Cartridges:** Import/export ZIP cartridges with `manifest.json`, browse
  assets, and pick a custom games folder via SAF.
- **Starter Templates:** One-tap generator in the navigation drawer for a
  Python CLI script, a 3-layer stacked `<canvas>` game, and a Python/JS
  hybrid bridge demo.
- **Built-in Code Editor & REPL:** Switch between Play and Edit modes, save to
  internal storage or a custom SAF folder, live syntax validation, and run
  quick Python/Lua expressions from the console bar. Shell-style REPL input
  routes to the built-in terminal.
- **Built-in Terminal:** Termux-style shell anchored to the games folder,
  with extra keys, history, image viewing, and file routing guards.
- **Modern Dark UI:** Navigation drawer, fullscreen toggle, virtual gamepad,
  language badges, clear/stop console controls, and card-level
  delete/edit/play actions.

See `readme.txt` for the detailed engine inventory.

## Building
There is no Gradle wrapper in the repo yet; CI installs Gradle 8.7 and
JDK 17, then builds the debug APK:

```
gradle assembleDebug
```

## CI Build
Built automatically on push to `main` and `feature/**` via
`.github/workflows/android_build.yml` (`PythonGameLoader-Debug-APK`).
CI currently compiles only — there are no unit tests or lint checks yet.

## Native game path (v3.0)
- GLES3 renderer: merged GLB loader (all node primitives + matrices),
  instanced tinted fleets, GLSL sky, hemisphere/specular/rim lighting.
- Native touch HUD overlay owns gameplay input; menus stay tappable.
- Bridge actions: `native_surface`, `gl_mesh`, `gl_instances` (x,y,z,scale,tint),
  `gl_state`, `gl_fps`, `hud_state`, `sql` (SQLite persistent state).
- Signed release builds via GitHub Actions secrets
  (`SIGNING_KEY_BASE64`, store/key passwords, `KEY_ALIAS`).
- Long-press a library card for cartridge details; editor warns on unsaved edits.
