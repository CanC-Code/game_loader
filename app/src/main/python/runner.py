import io
import os
import sys
import runpy
import contextlib
import traceback

SUPPORTED_EXTS = (".py", ".html", ".htm", ".js")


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


def run_sample() -> str:
    return "Hello from Chaquopy Python 3.11!\nImport .py or .html/.htm games to run them inside app storage."
