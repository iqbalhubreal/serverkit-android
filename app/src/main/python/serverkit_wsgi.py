"""WSGI bridge for Serverkit's Python mode.

Kotlin (through Chaquopy) calls:
    load(key, folder, entry, obj_name)   import the user's app
    handle(key, method, path, query, headers_json, body_path, host, port, remote, tmp_dir)
    unload(key)
    logs() / clear_logs()                what the apps printed

Request bodies arrive as a file path and large responses leave as one, so big uploads and
downloads never have to fit in memory.
"""
import collections
import importlib
import importlib.util
import io
import json
import os
import sys
import tempfile
import threading
import traceback

_apps = {}
_paths = {}
_folders = {}
_log = collections.deque(maxlen=500)

_EXTRA_PATHS = ("vendor", "site-packages", "libs")
SPILL_BYTES = 1024 * 1024
script_active = False      # set by serverkit_run while a script is running


class _Tee(io.TextIOBase):
    """Passes output on to the original stream and keeps the last lines for the app's log screen."""

    encoding = "utf-8"
    errors = "replace"

    def __getattr__(self, name):          # .buffer and anything else the original stream has
        return getattr(self.__dict__["stream"], name)

    def __init__(self, stream):
        self.stream = stream
        self.partial = ""

    def writable(self):
        return True

    def write(self, text):
        run = getattr(threading.current_thread(), "_sk_run", None)
        if run is not None:                     # a script: show it on its output screen
            return run.write(text)
        if self.stream is not None:
            self.stream.write(text)
        lines = (self.partial + text).split("\n")
        self.partial = lines.pop()[-2000:]
        _log.extend(line[:2000] for line in lines)
        return len(text)

    def flush(self):
        if self.stream is not None:
            self.stream.flush()


if not isinstance(sys.stdout, _Tee):
    sys.stdout = _Tee(sys.stdout)
    sys.stderr = _Tee(sys.stderr)


def logs():
    return "\n".join(list(_log))


def clear_logs():
    _log.clear()


def _purge(folder):
    """Forget every module that was imported from a user folder."""
    prefix = os.path.realpath(folder) + os.sep
    for name, mod in list(sys.modules.items()):
        f = getattr(mod, "__file__", None)
        if f and not name.startswith("serverkit_app_"):
            try:
                if os.path.realpath(f).startswith(prefix):
                    del sys.modules[name]
            except Exception:
                pass


def _drop_paths(key):
    for p in _paths.pop(key, []):
        while p in sys.path:
            sys.path.remove(p)


def load(key, folder, entry, obj_name):
    _drop_paths(key)
    _apps.pop(key, None)
    _folders[key] = folder
    # Also forget the other apps' modules, so two folders that both have e.g. utils.py
    # each import their own. (Already-running apps keep their references.)
    for other in list(_folders.values()):
        _purge(other)

    paths = [folder] + [os.path.join(folder, d) for d in _EXTRA_PATHS if os.path.isdir(os.path.join(folder, d))]
    sys.path[:0] = paths
    _paths[key] = paths
    importlib.invalidate_caches()
    # So open("data.json") and sqlite3.connect("app.db") work. The working folder belongs to the
    # whole process: with several Python servers, the one loaded last wins.
    # ...but never pull the folder out from under a running script.
    if not script_active:
        os.chdir(folder)

    path = os.path.join(folder, entry)
    name = "serverkit_app_" + key
    spec = importlib.util.spec_from_file_location(name, path)
    module = importlib.util.module_from_spec(spec)
    sys.modules[name] = module
    try:
        spec.loader.exec_module(module)
        app = None
        for candidate in (obj_name, "application", "app"):
            found = getattr(module, candidate, None)
            if callable(found):
                app = found
                break
        if app is None and callable(getattr(module, "create_app", None)):
            app = module.create_app()
    except BaseException as e:            # includes SystemExit from scripts that call sys.exit()
        text = traceback.format_exc()
        sys.stderr.write(text)
        raise RuntimeError("%s: %s\n\n%s" % (type(e).__name__, e, text[-3000:]))
    if app is None:
        raise RuntimeError(
            "%s must define a WSGI app named 'app' (or 'application', or a create_app() function). "
            "For Flask: app = Flask(__name__)" % entry)
    _apps[key] = app


def unload(key):
    _apps.pop(key, None)
    _drop_paths(key)
    folder = _folders.pop(key, None)
    if folder:
        _purge(folder)
    sys.modules.pop("serverkit_app_" + key, None)


def _plain(code, reason, text):
    return [code, reason, json.dumps([["Content-Type", "text/plain; charset=utf-8"]]), text.encode("utf-8"), ""]


def handle(key, method, path, query, headers_json, body_path, host, port, remote, tmp_dir):
    app = _apps.get(key)
    if app is None:
        return _plain(503, "Service Unavailable", "The Python app is not loaded.")

    headers = json.loads(headers_json)
    body = open(body_path, "rb") if body_path else io.BytesIO()
    environ = {
        "REQUEST_METHOD": method,
        "SCRIPT_NAME": "",
        # PEP 3333: PATH_INFO is the UTF-8 bytes of the path, decoded as latin-1.
        "PATH_INFO": path.encode("utf-8").decode("latin-1"),
        "QUERY_STRING": query or "",
        "SERVER_NAME": host,
        "SERVER_PORT": str(port),
        "SERVER_PROTOCOL": "HTTP/1.1",
        "REMOTE_ADDR": remote or "",
        "CONTENT_LENGTH": str(os.path.getsize(body_path) if body_path else 0),
        "wsgi.version": (1, 0),
        "wsgi.url_scheme": "http",
        "wsgi.input": body,
        "wsgi.errors": sys.stderr,
        "wsgi.multithread": True,
        "wsgi.multiprocess": False,
        "wsgi.run_once": False,
    }
    for k, v in headers.items():
        kl = k.lower()
        if kl == "content-type":
            environ["CONTENT_TYPE"] = v
        elif kl not in ("content-length", "transfer-encoding"):
            environ["HTTP_" + k.upper().replace("-", "_")] = v
    environ.setdefault("HTTP_HOST", "%s:%s" % (host, port))

    state = {}
    chunks = []
    size = 0
    spill = None
    spill_path = ""

    def write(chunk):
        nonlocal size, spill, spill_path
        if not chunk:
            return
        if not isinstance(chunk, (bytes, bytearray, memoryview)):
            chunk = str(chunk).encode("utf-8")
        size += len(chunk)
        if spill is None:
            chunks.append(bytes(chunk))
            if size > SPILL_BYTES:
                fd, spill_path = tempfile.mkstemp(prefix="resp-", dir=tmp_dir)
                spill = os.fdopen(fd, "wb")
                spill.writelines(chunks)
                chunks.clear()
        else:
            spill.write(chunk)

    def start_response(status, response_headers, exc_info=None):
        state["status"] = status
        state["headers"] = response_headers
        return write

    try:
        result = app(environ, start_response)
        try:
            for chunk in result:
                write(chunk)
        finally:
            close = getattr(result, "close", None)
            if close:
                close()
    except BaseException:
        text = traceback.format_exc()
        sys.stderr.write(text)
        if spill is not None:
            spill.close()
            os.remove(spill_path)
        return _plain(500, "Internal Server Error", "500 Python error\n\n" + text)
    finally:
        body.close()
        if spill is not None:
            spill.close()

    code_text, _, reason = state.get("status", "500 Internal Server Error").partition(" ")
    try:
        code = int(code_text)
    except ValueError:
        code, reason = 500, "Internal Server Error"
    return [code, reason, json.dumps([[k, v] for k, v in state.get("headers", [])]),
            b"".join(chunks), spill_path]
