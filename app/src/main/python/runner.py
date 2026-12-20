import io
import os
import sys
import json
import runpy
import contextlib
import traceback

SUPPORTED_EXTS = (".py", ".html", ".htm", ".js", ".lua", ".c")
_BRIDGE_STATE = {"count": 0, "last": "ready"}


def list_games(games_dir: str) -> list[str]:
    os.makedirs(games_dir, exist_ok=True)
    return sorted(
        f for f in os.listdir(games_dir)
        if f.lower().endswith(SUPPORTED_EXTS)
    )


def run_script(script_path: str) -> str:
    buf = io.StringIO()
    work_dir = os.path.dirname(os.path.abspath(script_path))
    old_cwd = os.getcwd()
    added_path = False
    try:
        if work_dir not in sys.path:
            sys.path.insert(0, work_dir)
            added_path = True
        os.chdir(work_dir)
        with contextlib.redirect_stdout(buf), contextlib.redirect_stderr(buf):
            runpy.run_path(script_path, run_name="__main__")
    except Exception:
        traceback.print_exc(file=buf)
    finally:
        os.chdir(old_cwd)
        if added_path and work_dir in sys.path:
            sys.path.remove(work_dir)
    return buf.getvalue() or "(finished with no output)"


def eval_expr(code: str) -> str:
    buf = io.StringIO()
    try:
        with contextlib.redirect_stdout(buf), contextlib.redirect_stderr(buf):
            try:
                res = eval(code, _BRIDGE_STATE)
                if res is not None:
                    print(repr(res))
            except SyntaxError:
                exec(code, _BRIDGE_STATE)
    except Exception:
        traceback.print_exc(file=buf)
    return buf.getvalue() or "(ok)"


def handle_bridge(payload_json: str, work_dir: str = "") -> str:
    """Called from WebView JS via window.GameBridge.send(json)."""
    try:
        msg = json.loads(payload_json)
        action = msg.get("action", "ping")

        if action == "ping":
            return json.dumps({"ok": True, "reply": "pong from Python 3.11", "count": _BRIDGE_STATE["count"]})

        if action == "step":
            _BRIDGE_STATE["count"] += 1
            delta = msg.get("delta", 1)
            _BRIDGE_STATE["count"] = _BRIDGE_STATE["count"] - 1 + delta
            return json.dumps({"ok": True, "count": _BRIDGE_STATE["count"], "echo": msg.get("input", "")})

        if action == "eval":
            out = eval_expr(str(msg.get("code", "")))
            return json.dumps({"ok": True, "output": out})

        if action == "run_file" and work_dir:
            target = os.path.join(work_dir, str(msg.get("file", "")))
            if os.path.isfile(target):
                return json.dumps({"ok": True, "output": run_script(target)})
            return json.dumps({"ok": False, "error": f"File not found: {target}"})

        return json.dumps({"ok": True, "received": msg})
    except Exception as e:
        return json.dumps({"ok": False, "error": str(e)})


def run_sample() -> str:
    return "Hello from Chaquopy Python 3.11!\nUse ☰ → Add Starter Templates to generate Python, Multi-Layer Canvas, and Hybrid Bridge demos."


def validate_code(code: str, lang: str = "py") -> str:
    """Fast, non-executing syntax validation returning JSON {ok, line, col, message}."""
    import ast
    if lang == "py":
        try:
            ast.parse(code)
            return json.dumps({"ok": True, "message": "Syntax OK (Python AST)"})
        except SyntaxError as e:
            return json.dumps({
                "ok": False,
                "line": e.lineno or 1,
                "col": e.offset or 1,
                "message": e.msg or "SyntaxError"
            })
    return json.dumps({"ok": True, "message": "OK"})
