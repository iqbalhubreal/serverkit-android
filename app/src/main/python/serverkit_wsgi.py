"""WSGI bridge for Serverkit's Python mode.

Kotlin (through Chaquopy) calls:
    load(key, folder, entry, obj_name)   import the user's app
    handle(key, method, path, query, headers_json, body_b64, host, port, remote)
    unload(key)

Bodies cross the boundary as base64 text so bytes survive the Java <-> Python conversion.
"""
import base64
import importlib
import importlib.util
import io
import json
import os
import sys
import traceback

_apps = {}
_paths = {}

_EXTRA_PATHS = ("vendor", "site-packages", "libs")


def _purge(folder):
    """Forget every module that was imported from the user's folder, so edits are picked up."""
    prefix = os.path.realpath(folder) + os.sep
    for name, mod in list(sys.modules.items()):
        f = getattr(mod, "__file__", None)
        if f:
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
    _purge(folder)

    paths = [folder] + [os.path.join(folder, d) for d in _EXTRA_PATHS if os.path.isdir(os.path.join(folder, d))]
    sys.path[:0] = paths
    _paths[key] = paths
    importlib.invalidate_caches()

    path = os.path.join(folder, entry)
    spec = importlib.util.spec_from_file_location("serverkit_app_" + key, path)
    module = importlib.util.module_from_spec(spec)
    sys.modules[spec.name] = module
    try:
        spec.loader.exec_module(module)
    except BaseException as e:            # includes SystemExit from scripts that call sys.exit()
        traceback.print_exc()
        raise RuntimeError("%s: %s" % (type(e).__name__, e))

    app = None
    for name in (obj_name, "application", "app"):
        cand = getattr(module, name, None)
        if callable(cand):
            app = cand
            break
    if app is None and callable(getattr(module, "create_app", None)):
        app = module.create_app()
    if app is None:
        raise RuntimeError(
            "%s must define a WSGI app named 'app' (or 'application', or a create_app() function). "
            "For Flask: app = Flask(__name__)" % entry)
    _apps[key] = app


def unload(key):
    _apps.pop(key, None)
    _drop_paths(key)


def _b64(data):
    return base64.b64encode(data).decode("ascii")


def _plain(code, reason, text):
    return [code, reason, json.dumps([["Content-Type", "text/plain; charset=utf-8"]]), _b64(text.encode("utf-8"))]


def handle(key, method, path, query, headers_json, body_b64, host, port, remote):
    app = _apps.get(key)
    if app is None:
        return _plain(503, "Service Unavailable", "The Python app is not loaded.")

    headers = json.loads(headers_json)
    body = base64.b64decode(body_b64) if body_b64 else b""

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
        "CONTENT_LENGTH": str(len(body)),
        "wsgi.version": (1, 0),
        "wsgi.url_scheme": "http",
        "wsgi.input": io.BytesIO(body),
        "wsgi.errors": sys.stderr,
        "wsgi.multithread": True,
        "wsgi.multiprocess": False,
        "wsgi.run_once": False,
    }
    for k, v in headers.items():
        kl = k.lower()
        if kl == "content-type":
            environ["CONTENT_TYPE"] = v
        elif kl == "content-length":
            continue
        else:
            environ["HTTP_" + k.upper().replace("-", "_")] = v
    environ.setdefault("HTTP_HOST", "%s:%s" % (host, port))

    state = {}
    out = []

    def start_response(status, response_headers, exc_info=None):
        state["status"] = status
        state["headers"] = response_headers
        return out.append

    try:
        result = app(environ, start_response)
        try:
            for chunk in result:
                if chunk:
                    out.append(chunk)
        finally:
            close = getattr(result, "close", None)
            if close:
                close()
    except BaseException:
        text = traceback.format_exc()
        sys.stderr.write(text)
        return _plain(500, "Internal Server Error", "500 Python error\n\n" + text)

    status = state.get("status", "500 Internal Server Error")
    code_text, _, reason = status.partition(" ")
    try:
        code = int(code_text)
    except ValueError:
        code, reason = 500, "Internal Server Error"
    payload = b"".join(c if isinstance(c, bytes) else str(c).encode("utf-8") for c in out)
    return [code, reason, json.dumps([[k, v] for k, v in state.get("headers", [])]), _b64(payload)]
