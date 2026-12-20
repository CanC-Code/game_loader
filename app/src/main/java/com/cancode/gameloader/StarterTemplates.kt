package com.cancode.gameloader

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.ImageView
import android.graphics.BitmapFactory
import java.util.concurrent.ConcurrentHashMap
import android.text.style.ForegroundColorSpan
import android.view.HapticFeedbackConstants
import android.content.pm.ActivityInfo
import android.provider.OpenableColumns
import android.text.Editable
import android.text.Spannable
import android.text.TextWatcher
import android.text.style.BackgroundColorSpan
import android.text.method.ScrollingMovementMethod
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.view.MotionEvent
import android.webkit.ConsoleMessage
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.GravityCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.documentfile.provider.DocumentFile
import androidx.drawerlayout.widget.DrawerLayout
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import com.google.android.material.button.MaterialButton
import com.google.android.material.navigation.NavigationView
import org.json.JSONObject
import org.luaj.vm2.lib.jse.JsePlatform
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import java.util.zip.ZipEntry
import android.media.MediaPlayer
import java.io.PrintStream
import java.util.concurrent.Executors
import java.util.concurrent.Future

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

    File(internalGamesDir, "hello_python.py").writeText(pyHello)
    File(internalGamesDir, "multilayer_canvas.html").writeText(multiLayerHtml)
    val luaHello = """
        print("Hello from Lua 5.2 (LuaJ)!")
        for i = 1, 5 do
            print("Lua tick " .. i .. "/5")
        end
    """.trimIndent()

    File(internalGamesDir, "hybrid_bridge.html").writeText(hybridHtml)
    File(internalGamesDir, "hello_lua.lua").writeText(luaHello)

    setMode(editMode = false)
    outputView.text = "Added 4 starter templates:\n• hello_python.py\n• multilayer_canvas.html\n• hybrid_bridge.html\n• hello_lua.lua"
    refreshList()
}

