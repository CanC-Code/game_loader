import ast
import io
import os
import sys
import json
import runpy
import contextlib
import traceback
import time

_WATCHDOG_SECONDS = 30.0
_STDIN_CAP = 65_536


@contextlib.contextmanager
def _redirect_stdin(stream):
    # contextlib has redirect_stdout/stderr but no redirect_stdin.
    old = sys.stdin
    sys.stdin = stream
    try:
        yield
    finally:
        sys.stdin = old


class _LineWriter(io.TextIOBase):
    """Stdout/stderr sink that forwards each completed line to emit()
    as it is printed (engine 5.3 streaming), keeping the full text for
    the final reply. A trailing partial line is emitted on close()."""

    def __init__(self, emit):
        self._emit = emit
        self._buf = io.StringIO()
        self._pending = ""

    def writable(self):
        return True

    def write(self, s):
        if not isinstance(s, str):
            s = str(s)
        self._buf.write(s)
        self._pending += s
        while "\n" in self._pending:
            line, self._pending = self._pending.split("\n", 1)
            self._emit(line + "\n")
        return len(s)

    def flush(self):
        pass

    def close_stream(self):
        if self._pending:
            self._emit(self._pending)
            self._pending = ""

    def getvalue(self):
        return self._buf.getvalue()
def _watchdog_tracer(deadline):
    def tracer(frame, event, arg):
        if time.monotonic() > deadline:
            raise TimeoutError(f"script exceeded {_WATCHDOG_SECONDS:.0f}s watchdog (possible infinite loop)")
        return tracer
    return tracer

SUPPORTED_EXTS = (".py", ".html", ".htm", ".js", ".lua", ".c")
_BRIDGE_STATE = {"count": 0, "last": "ready"}
# REPL variables persist across eval_expr calls, in their own namespace so
# they can't collide with (or overwrite) bridge state.
_REPL_GLOBALS = {}


def list_games(games_dir: str) -> list[str]:
    os.makedirs(games_dir, exist_ok=True)
    return sorted(
        f for f in os.listdir(games_dir)
        if f.lower().endswith(SUPPORTED_EXTS)
    )


def _purge_game_modules(work_dir: str) -> None:
    """Drop cached modules imported from the game folder so editing a
    helper module and re-running main picks up the new code."""
    base = os.path.realpath(work_dir)
    for name, mod in list(sys.modules.items()):
        path = getattr(mod, "__file__", None)
        if path and os.path.realpath(path).startswith(base + os.sep):
            del sys.modules[name]
    # Stale .pyc (same size + mtime granularity) can resurrect old code.
    cache = os.path.join(base, "__pycache__")
    if os.path.isdir(cache):
        for f in os.listdir(cache):
            try:
                os.remove(os.path.join(cache, f))
            except OSError:
                pass


def run_script(script_path: str, stdin_text: str = "", emit=None) -> str:
    buf = _LineWriter(emit) if emit is not None else io.StringIO()
    work_dir = os.path.dirname(os.path.abspath(script_path))
    old_cwd = os.getcwd()
    added_path = False
    try:
        if work_dir not in sys.path:
            sys.path.insert(0, work_dir)
            added_path = True
        _purge_game_modules(work_dir)
        os.chdir(work_dir)
        # Queued stdin (engine 5.3): input()/readline read the supplied
        # lines, then EOF -- never the app's real stdin, so a script
        # waiting for input cannot block the bridge thread forever.
        stdin = io.StringIO((stdin_text or "")[:_STDIN_CAP])
        with contextlib.redirect_stdout(buf), contextlib.redirect_stderr(buf), \
                _redirect_stdin(stdin):
            sys.settrace(_watchdog_tracer(time.monotonic() + _WATCHDOG_SECONDS))
            try:
                runpy.run_path(script_path, run_name="__main__")
            finally:
                sys.settrace(None)
    except SystemExit as e:
        # A game calling sys.exit()/exit() is quitting normally, not crashing
        # the host. Report the code instead of letting it propagate.
        code = e.code
        if code not in (None, 0):
            print(f"[exit {code}]", file=buf)
    except EOFError:
        print("[stdin EOF]", file=buf)
    except BaseException:
        traceback.print_exc(file=buf)
    finally:
        if isinstance(buf, _LineWriter):
            buf.close_stream()
        try:
            os.chdir(old_cwd)
        except OSError:
            pass
        if added_path and work_dir in sys.path:
            sys.path.remove(work_dir)
    return buf.getvalue() or "(finished with no output)"


def eval_expr(code: str, stdin_text: str = "", emit=None) -> str:
    buf = _LineWriter(emit) if emit is not None else io.StringIO()
    try:
        stdin = io.StringIO((stdin_text or "")[:_STDIN_CAP])
        with contextlib.redirect_stdout(buf), contextlib.redirect_stderr(buf), \
                _redirect_stdin(stdin):
            try:
                tree = ast.parse(code, mode="exec")
            except SyntaxError:
                # Let eval/exec raise the real error below.
                tree = None
            if tree is not None and tree.body and isinstance(tree.body[-1], ast.Expr):
                # Echo the final expression like a real REPL:
                # "x = 1; x + 1" -> 2, not "(ok)".
                last = tree.body.pop()
                if tree.body:
                    exec(compile(tree, "<repl>", "exec"), _REPL_GLOBALS)
                res = eval(
                    compile(ast.Expression(last.value), "<repl>", "eval"),
                    _REPL_GLOBALS,
                )
                if res is not None:
                    print(repr(res))
            elif tree is not None:
                exec(compile(tree, "<repl>", "exec"), _REPL_GLOBALS)
            else:
                exec(code, _REPL_GLOBALS)
    except SystemExit as e:
        if e.code not in (None, 0):
            print(f"[exit {e.code}]", file=buf)
    except EOFError:
        print("[stdin EOF]", file=buf)
    except BaseException:
        traceback.print_exc(file=buf)
    if isinstance(buf, _LineWriter):
        buf.close_stream()
    return buf.getvalue() or "(ok)"


def handle_bridge(payload_json: str, work_dir: str = "") -> str:
    """Called from WebView JS via window.GameBridge.send(json)."""
    return _handle_bridge(payload_json, work_dir, None)


def handle_bridge_stream(payload_json: str, work_dir: str = "", emitter=None) -> str:
    """Engine 5.3: like handle_bridge, but printed lines are forwarded
    to emitter.emit(chunk) as the script produces them (Kotlin bridge
    object), or emitter(chunk) when a plain callable is passed."""
    if emitter is None:
        return _handle_bridge(payload_json, work_dir, None)
    emit = getattr(emitter, "emit", None)
    if not callable(emit):
        emit = emitter if callable(emitter) else None
    return _handle_bridge(payload_json, work_dir, emit)


def _handle_bridge(payload_json: str, work_dir: str, emit) -> str:
    try:
        msg = json.loads(payload_json)
        action = msg.get("action", "ping")
        stdin_text = str(msg.get("stdin", "") or "")[:_STDIN_CAP]

        if action == "ping":
            return json.dumps({"ok": True, "reply": "pong from Python 3.11", "count": _BRIDGE_STATE["count"]})

        if action == "step":
            delta = msg.get("delta", 1)
            _BRIDGE_STATE["count"] += delta
            return json.dumps({"ok": True, "count": _BRIDGE_STATE["count"], "echo": msg.get("input", "")})

        if action == "eval":
            out = eval_expr(str(msg.get("code", "")), stdin_text, emit)
            return json.dumps({"ok": True, "output": out})

        if action == "run_file":
            if not work_dir:
                return json.dumps({"ok": False, "error": "no active cartridge"})
            base = os.path.realpath(work_dir)
            target = os.path.realpath(os.path.join(base, str(msg.get("file", ""))))
            # Same canonical-path guard the Kotlin bridge uses: the file
            # must stay inside the active cartridge directory.
            if os.path.commonpath([base, target]) != base:
                return json.dumps({"ok": False, "error": "File outside cartridge"})
            if os.path.isfile(target):
                return json.dumps({"ok": True,
                                   "output": run_script(target, stdin_text, emit)})
            return json.dumps({"ok": False, "error": f"File not found: {target}"})

        # Unknown actions are errors, not false successes a game can't detect.
        return json.dumps({"ok": False, "error": f"unknown action: {action}"})
    except Exception as e:
        return json.dumps({"ok": False, "error": str(e)})


def run_sample() -> str:
    return "Hello from Chaquopy Python 3.11!\nUse ☰ → Add Starter Templates to generate Python, Multi-Layer Canvas, and Hybrid Bridge demos."


def validate_code(code: str, lang: str = "py") -> str:
    """Fast, non-executing syntax validation returning JSON {ok, line, col, message}."""
    if lang == "py":
        try:
            # compile() catches top-level return/await that ast.parse accepts.
            compile(code, "<editor>", "exec")
            return json.dumps({"ok": True, "message": "Syntax OK (Python compiler)"})
        except SyntaxError as e:
            return json.dumps({
                "ok": False,
                "line": e.lineno or 1,
                "col": e.offset or 1,
                "message": e.msg or "SyntaxError"
            })
    return json.dumps({"ok": True, "message": "OK"})
