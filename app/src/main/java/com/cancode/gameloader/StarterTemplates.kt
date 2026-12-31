package com.cancode.gameloader

import androidx.documentfile.provider.DocumentFile
import java.io.File

internal fun MainActivity.installStarterTemplates() {
    val pyHello = """
        import platform
        print("Hello from Python", platform.python_version())
        for i in range(1, 6):
            print(f"Tick {i}/5")
    """.trimIndent()

    val multiLayerHtml = """
        <!DOCTYPE html>
        <html>
        <head>
        <meta name="viewport" content="width=device-width,initial-scale=1,user-scalable=no">
        <style>
          body { margin:0; background:#0f1117; overflow:hidden; font-family:monospace; color:#00d4aa; }
          canvas { position:absolute; inset:0; width:100vw; height:100vh; }
          #hud { pointer-events:none; }
        </style>
        </head>
        <body>
        <canvas id="bg"></canvas>
        <canvas id="world"></canvas>
        <canvas id="hud"></canvas>
        <script>
          const ids = ["bg","world","hud"];
          const ctx = {};
          let w, h, x = 80, y = 120, vx = 3.2, vy = 2.6, taps = 0;
          function resize() {
            w = window.innerWidth; h = window.innerHeight;
            ids.forEach(id => {
              const c = document.getElementById(id);
              c.width = w; c.height = h;
              ctx[id] = c.getContext("2d");
            });
            ctx.bg.fillStyle = "#0f1117";
            ctx.bg.fillRect(0, 0, w, h);
            ctx.bg.strokeStyle = "#1d2230";
            for (let gx = 0; gx < w; gx += 32) { ctx.bg.beginPath(); ctx.bg.moveTo(gx,0); ctx.bg.lineTo(gx,h); ctx.bg.stroke(); }
            for (let gy = 0; gy < h; gy += 32) { ctx.bg.beginPath(); ctx.bg.moveTo(0,gy); ctx.bg.lineTo(w,gy); ctx.bg.stroke(); }
          }
          window.addEventListener("resize", resize);
          window.addEventListener("pointerdown", e => { x = e.clientX; y = e.clientY; taps++; });
          resize();
          function loop() {
            ctx.world.clearRect(0, 0, w, h);
            x += vx; y += vy;
            if (x < 20 || x > w - 20) vx *= -1;
            if (y < 20 || y > h - 20) vy *= -1;
            ctx.world.fillStyle = "#7c5cff";
            ctx.world.beginPath(); ctx.world.arc(x, y, 20, 0, Math.PI * 2); ctx.world.fill();
            ctx.hud.clearRect(0, 0, w, h);
            ctx.hud.fillStyle = "#00d4aa";
            ctx.hud.font = "16px monospace";
            ctx.hud.fillText("3-Layer Canvas | Tap to move | Taps: " + taps, 16, 36);
            requestAnimationFrame(loop);
          }
          loop();
        </script>
        </body>
        </html>
    """.trimIndent()

    val hybridHtml = """
        <!DOCTYPE html>
        <html>
        <head>
        <meta name="viewport" content="width=device-width,initial-scale=1">
        <style>
          body { background:#0f1117; color:#f1f3f9; font-family:monospace; padding:24px; text-align:center; }
          button { background:#7c5cff; color:#fff; border:none; border-radius:10px; padding:12px 20px; font-size:16px; margin:8px; }
          pre { background:#090b10; color:#00d4aa; padding:14px; border-radius:10px; text-align:left; overflow:auto; }
        </style>
        </head>
        <body>
          <h2>Python ↔ JS Hybrid Bridge</h2>
          <button onclick="send({action:'ping'})">Ping Python</button>
          <button onclick="send({action:'step',delta:1,input:'tap'})">Step +1 in Python</button>
          <pre id="log">Waiting for Python...</pre>
          <script>
            function send(obj) {
              if (window.GameBridge) window.GameBridge.send(JSON.stringify(obj));
              else document.getElementById("log").textContent = "GameBridge unavailable";
            }
            window.onPyMessage = function(res) {
              document.getElementById("log").textContent = JSON.stringify(res, null, 2);
            };
          </script>
        </body>
        </html>
    """.trimIndent()


    val luaHello = """
        print("Hello from Lua 5.2 (LuaJ)!")
        for i = 1, 5 do
            print("Lua tick " .. i .. "/5")
        end
    """.trimIndent()

    // Install into the ACTIVE folder (SAF if set, else internal) and never
    // overwrite a template the user has since edited.
    val templates = listOf(
        "hello_python.py" to pyHello,
        "multilayer_canvas.html" to multiLayerHtml,
        "hybrid_bridge.html" to hybridHtml,
        "hello_lua.lua" to luaHello
    )
    val added = mutableListOf<String>()
    val skipped = mutableListOf<String>()
    val folderUri = getSavedFolderUri()
    val tree = folderUri?.let { DocumentFile.fromTreeUri(this, it) }
    for ((name, content) in templates) {
        try {
            if (tree != null) {
                if (tree.findFile(name) != null) {
                    skipped.add(name)
                } else {
                    val mime = if (name.endsWith(".html")) "text/html" else "text/plain"
                    val doc = tree.createFile(mime, name)
                    val out = doc?.let { contentResolver.openOutputStream(it.uri, "wt") }
                    if (out != null) {
                        out.use { it.write(content.toByteArray()) }
                        added.add(name)
                    } else {
                        skipped.add(name)
                    }
                }
            } else {
                val dest = File(internalGamesDir, name)
                if (dest.exists()) {
                    skipped.add(name)
                } else {
                    dest.writeText(content)
                    added.add(name)
                }
            }
        } catch (_: Throwable) {
            skipped.add(name)
        }
    }

    setMode(editMode = false)
    outputView.text = buildString {
        if (added.isNotEmpty()) {
            append("Added starter templates:\n")
            added.forEach { append("• $it\n") }
        }
        if (skipped.isNotEmpty()) {
            append("Kept existing (not overwritten): ${skipped.joinToString(", ")}")
        }
    }.trim()
    refreshList()
    refreshEditorFileTabs()
}

