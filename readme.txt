GAME LOADER (com.cancode.gameloader) - MULTILINGUAL ENGINE README
====================================================================
Branch: main | Platform: Android (minSdk 24, compileSdk/targetSdk 34)

1. OVERVIEW
-----------
Game Loader is an Android multilingual cartridge host and authoring app built
for Termux-assisted workflows without /tmp usage. It combines script execution,
web/canvas workspaces, binary-safe media inspection, and an embedded shell.

2. RUNTIMES & BRIDGES
---------------------
- Python (Chaquopy 3.11 + app/src/main/python/runner.py):
  Executes scripts and REPL expressions. Detected symbols: list_games, run_script, eval_expr, handle_bridge, run_sample, validate_code.
- Lua (LuaJ 3.0.1):
  Embedded JVM Lua execution for gameplay/logic cartridges.
- C (PicoC + CMake/JNI in app/src/main/cpp/native_bridge.c):
  On-device C execution via gameloader_native. Detected JNI entrypoints: Java_com_cancode_gameloader_MainActivity_nativeSetSurface, Java_com_cancode_gameloader_MainActivity_nativeBlitClear, Java_com_cancode_gameloader_MainActivity_nativeDrawBatch, Java_com_cancode_gameloader_MainActivity_nativeInspectGltf, Java_com_cancode_gameloader_MainActivity_nativeCall, Java_com_cancode_gameloader_MainActivity_nativeTriggerPython, Java_com_cancode_gameloader_MainActivity_nativeRunC, Java_com_cancode_gameloader_MainActivity_nativeStartGlLoop, Java_com_cancode_gameloader_MainActivity_nativeStopGlLoop, Java_com_cancode_gameloader_MainActivity_nativeGetSurfaceSize, Java_com_cancode_gameloader_MainActivity_nativeSetGlShader, Java_com_cancode_gameloader_MainActivity_nativeSetGlState, Java_com_cancode_gameloader_MainActivity_nativeLoadGlMesh, Java_com_cancode_gameloader_MainActivity_nativeDeformGlMesh, Java_com_cancode_gameloader_MainActivity_nativeSetGlInstances, Java_com_cancode_gameloader_MainActivity_nativeSetGlTargetFps.
- Web / HTML5 / JS (WebView + SurfaceView + Virtual Gamepad):
  Interactive canvas studios, touch D-pad/A/B overlay, reload/fullscreen controls.

3. WORKSPACES & TOOLING
-----------------------
- Play Mode: Search, filter (ALL/PY/WEB/LUA), run cartridges, Stop/Clear, REPL.
- Edit Mode: Multi-file tabs, LinedCodeEditText, SyntaxValidator, templates, Save & Run.
- FileRoutingGuard.kt: Extension, image-header, and null-byte binary guard so
  images/binaries are not fed into text/Python parsers.
- ImageViewerDialog.kt: Inspects PNG, JPG/JPEG, WEBP, and PPM (P3/P6) with 1x/4x/8x
  zoom, nearest-neighbor toggle, checkerboard backdrop, copy-path, and terminal handoff.
- TerminalSession.kt & TerminalView.kt: /system/bin/sh anchored to the active
  project/games directory with HOME and TMPDIR under cache/term_tmp (no /tmp),
  extra keys, history, Ctrl+C kill, optional `termux` handoff, and library
  refresh callbacks on mv/cp/rm/mkdir.
- AssetManagerDialog.kt & FileExplorerDialog.kt: Asset previews, snippet insert,
  ZIP cartridge import/export, and guarded file routing.

4. KOTLIN SOURCE INVENTORY
--------------------------
  - AssetManagerDialog.kt
  - CartridgeManager.kt
  - FileExplorerDialog.kt
  - FileRoutingGuard.kt
  - GameEntry.kt
  - GameLibraryHelper.kt
  - ImageViewerDialog.kt
  - LinedCodeEditText.kt
  - MainActivity.kt
  - ScriptRunner.kt
  - StarterTemplates.kt
  - SyntaxValidator.kt
  - TaskScheduler.kt
  - TerminalSession.kt
  - TerminalView.kt

5. ASSET & SPRITE PIPELINE NOTES
--------------------------------
- Keep binary textures (.png, .ppm, .webp) out of Python source editors.
- For sequence-driven sprite authoring (e.g. PIXELSEQ / looping color streams),
  stage outputs under your active games or silver/ asset folders and verify in
  ImageViewerDialog before packaging.
- Confirm refreshGamesLibrary() / refreshList() preserves allGames/games after
  terminal mv/cp/rm/mkdir operations.

6. VERIFICATION COMMANDS (NO /TMP)
----------------------------------
  git status -sb
  gradle :app:compileDebugKotlin
  grep -rn "addJavascriptInterface\|Java_com_cancode" app/src/main/
  (No Gradle wrapper in the repo yet; CI installs Gradle 8.7 + JDK 17.)
7. AUTHORING & ROUTING NOTES
----------------------------
- Binary assets (.png, .jpg, .webp, .ppm) must stay out of code/Python editors;
  FileRoutingGuard.kt + ImageViewerDialog.kt handle inspection and pixel zoom.
- For text-driven sprite sequences (e.g. PIXELSEQ headers or looping symbol
  streams where index N wraps at row width), validate outputs as images before
  bundling into cartridges.
- Keep temporary backups (.bak) out of commits and avoid /tmp in Termux.
