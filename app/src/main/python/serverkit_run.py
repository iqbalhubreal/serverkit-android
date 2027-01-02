"""Runs one Python script at a time, like `python file.py` in a terminal.

Kotlin (through Chaquopy) calls:
    start(path, args)   begin running the file
    wait()              block until it has finished
    status(offset)      new output since `offset`, and whether it is waiting for input()
    send(text)          answer input()
    stop()              raise KeyboardInterrupt in the script

print(), input(), sys.argv and `if __name__ == "__main__"` work as they do on a computer. A script
that is busy inside a long native call (NumPy, a network read) stops when that call returns.
"""
import ctypes
import gc
import io
import json
import os
import queue
import runpy
import shlex
import sys
import threading
import time
import traceback

import serverkit_wsgi          # installs the stdout/stderr wrapper that routes print() here

MAX_OUTPUT = 200_000

_lock = threading.Lock()
_current = None
_count = 0


def _run_of_this_thread():
    return getattr(threading.current_thread(), "_sk_run", None)


class _Run:
    def __init__(self, number, path, args):
        self.number = number
        self.path = path
        self.job = path is None          # a package install, not a script
        self.args = args
        self.out = ""
        self.base = 0                  # characters already dropped from the front of `out`
        self.lines = queue.Queue()
        self.waiting = False
        self.stopping = False
        self.done = threading.Event()

    def write(self, text):
        with _lock:
            self.out += text
            extra = len(self.out) - MAX_OUTPUT
            if extra > 0:
                self.out = self.out[extra:]
                self.base += extra
        return len(text)


class _Stdin(io.TextIOBase):
    """input() and sys.stdin in a script read what is typed on the output screen."""

    encoding = "utf-8"

    def __init__(self, stream):
        self.stream = stream

    def readable(self):
        return True

    def readline(self, size=-1):
        run = _run_of_this_thread()
        if run is None:
            return self.stream.readline(size) if self.stream else ""
        run.waiting = True
        try:
            while not run.stopping:
                try:
                    return run.lines.get(timeout=0.2)
                except queue.Empty:
                    pass
            raise KeyboardInterrupt
        finally:
            run.waiting = False

    def read(self, size=-1):
        return self.readline(size)


# Threads started by a script belong to it, so their output shows up and Stop reaches them.
_thread_start = threading.Thread.start


def _start_thread(self):
    run = _run_of_this_thread()
    if run is not None:
        self._sk_run = run
    _thread_start(self)


# A sleeping thread cannot be interrupted, so scripts sleep in short steps.
_sleep = time.sleep


def _sleep_unless_stopped(seconds):
    run = _run_of_this_thread()
    if run is None or run.done.is_set() or not 0.2 < seconds:
        return _sleep(seconds)
    end = time.monotonic() + seconds
    while not run.stopping:
        left = end - time.monotonic()
        if left <= 0:
            return None
        _sleep(min(left, 0.2))
    raise KeyboardInterrupt


threading.Thread.start = _start_thread
time.sleep = _sleep_unless_stopped
sys.stdin = _Stdin(sys.stdin)


def _main(run, body):
    """Runs body(run) and reports how it ended."""
    started = time.monotonic()
    result = "Failed"
    try:
        body(run)
        result = "Finished"
    except KeyboardInterrupt:
        result = "Stopped"
    except SystemExit as e:
        if e.code is None or e.code == 0:
            result = "Finished"
        elif isinstance(e.code, int):
            result = "Exited with code %d" % e.code
        else:
            run.write("%s\n" % e.code)
            result = "Failed" if run.job else "Exited with code 1"
    except BaseException as e:
        if not run.stopping:
            tb = e.__traceback__
            while tb and tb.tb_frame.f_code.co_filename != run.path:      # hide the runner's frames
                tb = tb.tb_next
            run.write("".join(traceback.format_exception(type(e), e, tb or e.__traceback__)))
            if isinstance(e, ModuleNotFoundError) and not run.job:
                run.write("\nTip: add it under Python packages on the main screen. "
                          "The package name can differ from the import name.\n")
    finally:
        if run.stopping:
            result = "Stopped"
        # A stopped server can leave its listening socket behind, which would keep the port busy
        # for the next run. Nothing refers to it any more, so collecting closes it.
        try:
            gc.collect()
        except BaseException:
            pass
        run.write("\n[%s after %.1f s]\n" % (result, time.monotonic() - started))
        serverkit_wsgi.script_active = False
        run.done.set()


def _script(run):
    folder = os.path.dirname(run.path)
    paths = [folder] + [os.path.join(folder, d) for d in serverkit_wsgi._EXTRA_PATHS
                        if os.path.isdir(os.path.join(folder, d))]
    old_argv, old_cwd = sys.argv, os.getcwd()
    try:
        sys.path[:0] = paths
        serverkit_wsgi._purge(folder)          # pick up edits to the script's own modules
        os.chdir(folder)
        sys.argv = [run.path] + run.args
        runpy.run_path(run.path, run_name="__main__")
    finally:
        try:
            sys.argv = old_argv
            for p in paths:
                if p in sys.path:
                    sys.path.remove(p)
            serverkit_wsgi._purge(folder)
            os.chdir(old_cwd)
        except Exception:
            pass                                # e.g. the old folder has been deleted meanwhile


def _begin(path, args, body):
    global _current, _count
    if _current is not None and not _current.done.is_set():
        raise RuntimeError("Something is already running. Stop it first.")
    _count += 1
    run = _Run(_count, path, args)
    thread = threading.Thread(target=_main, args=(run, body), name="serverkit-script", daemon=True)
    thread._sk_run = run
    run.thread = thread
    _current = run
    serverkit_wsgi.script_active = True
    thread.start()
    return run.number


def start(path, args=""):
    return _begin(os.path.abspath(path), shlex.split(args or ""), _script)


def install_packages(text, site):
    """`pip install`, shown on the same output screen as scripts."""
    import serverkit_pip
    return _begin(None, [], lambda run: serverkit_pip.install(text, site))


def wait():
    run = _current
    if run is not None:
        run.done.wait()


def status(offset=0):
    run = _current
    if run is None:
        return json.dumps({"run": 0, "running": False, "waiting": False, "text": "", "next": 0})
    with _lock:
        text = run.out[max(offset - run.base, 0):]
        end = run.base + len(run.out)
    return json.dumps({"run": run.number, "running": not run.done.is_set(), "waiting": run.waiting, "job": run.job,
                       "text": text, "next": end})


def send(text):
    run = _current
    if run is not None and not run.done.is_set():
        run.write(text + "\n")                  # show what was typed, like a terminal
        run.lines.put(text + "\n")


def _interrupt(thread):
    if thread.ident and thread.is_alive():
        ctypes.pythonapi.PyThreadState_SetAsyncExc(
            ctypes.c_ulong(thread.ident), ctypes.py_object(KeyboardInterrupt))


def _stop_stragglers(run):
    """Interrupts threads the script left running, after it has had a moment to tidy up."""
    def threads(including_script):
        return [t for t in threading.enumerate()
                if getattr(t, "_sk_run", None) is run and (including_script or t is not run.thread)]

    run.done.wait(1.0)
    _sleep(0.3)
    for thread in threads(False):
        _interrupt(thread)
    if not run.done.wait(2.0):              # still busy: try everything once more
        for thread in threads(True):
            _interrupt(thread)


def stop():
    run = _current
    if run is None or run.stopping:
        return
    run.stopping = True
    # Only the script itself at first. Servers such as uvicorn close their own helper threads,
    # and would wait forever if those were interrupted while they were doing so.
    _interrupt(run.thread)
    watcher = threading.Thread(target=_stop_stragglers, args=(run,), daemon=True)
    _thread_start(watcher)
    try:                                        # end a running serverkit_ffmpeg.run() too
        from com.arthenica.ffmpegkit import FFmpegKit
        FFmpegKit.cancel()
    except Exception:
        pass
