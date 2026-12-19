import io
import os
import runpy
import contextlib
import traceback


def list_games(games_dir: str) -> list[str]:
    os.makedirs(games_dir, exist_ok=True)
    return sorted(f for f in os.listdir(games_dir) if f.endswith(".py"))


def run_script(script_path: str) -> str:
    buf = io.StringIO()
    try:
        with contextlib.redirect_stdout(buf), contextlib.redirect_stderr(buf):
            runpy.run_path(script_path, run_name="__main__")
    except Exception:
        traceback.print_exc(file=buf)
    return buf.getvalue() or "(finished with no output)"


def run_sample() -> str:
    return "Hello from Chaquopy Python 3.11!\nImport any .py file to run it inside app storage."
