"""The on-phone package installer, against a small local copy of both repositories."""
import functools
import hashlib
import http.server
import importlib
import io
import json
import os
import shutil
import stat
import sys
import tempfile
import threading
import unittest
import zipfile
from contextlib import redirect_stdout
from unittest import mock

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "app", "src", "main", "python"))
sys.dont_write_bytecode = True
os.environ["NO_PROXY"] = os.environ["no_proxy"] = "127.0.0.1,localhost"

import serverkit_pip  # noqa: E402
from packaging.tags import sys_tags  # noqa: E402

NATIVE = str(next(sys_tags()))          # a tag this computer accepts, standing in for the phone's
FOREIGN = "cp313-cp313-ios_13_0_arm64_iphoneos"


class _Quiet(http.server.SimpleHTTPRequestHandler):
    def log_message(self, *args):
        pass


class Repository:
    def __init__(self, root):
        self.root = root
        self.files = {}          # (kind, name) -> entries

    def add(self, name, version, files=None, requires=(), tag="py3-none-any", kind="pypi", sha=None):
        module = name.replace("-", "_")
        filename = "%s-%s-%s.whl" % (module, version, tag)
        info = "%s-%s.dist-info" % (module, version)
        metadata = "Metadata-Version: 2.1\nName: %s\nVersion: %s\n" % (name, version)
        metadata += "".join("Requires-Dist: %s\n" % r for r in requires)
        data = io.BytesIO()
        with zipfile.ZipFile(data, "w") as wheel:
            for path, text in (files or {module + "/__init__.py": "VERSION = %r\n" % version}).items():
                wheel.writestr(path, text)
            wheel.writestr(info + "/METADATA", metadata)
        os.makedirs(os.path.join(self.root, "files"), exist_ok=True)
        with open(os.path.join(self.root, "files", filename), "wb") as f:
            f.write(data.getvalue())
        self.files.setdefault((kind, name), []).append(
            (filename, sha or hashlib.sha256(data.getvalue()).hexdigest()))
        folder = os.path.join(self.root, kind, name)
        os.makedirs(folder, exist_ok=True)
        entries = self.files[(kind, name)]
        with open(os.path.join(folder, "index.html"), "w") as f:
            if kind == "pypi":          # PyPI answers with JSON
                json.dump({"files": [{"filename": n, "url": "../../files/" + n, "hashes": {"sha256": h}}
                                     for n, h in entries]}, f)
            else:                       # Chaquopy is a plain list of links
                f.write("".join('<a href="../../files/%s">%s</a>\n' % (n, n) for n, _ in entries))


class InstallerTest(unittest.TestCase):
    def setUp(self):
        self.dir = tempfile.mkdtemp()
        self.site = os.path.join(self.dir, "site")
        self.repo = Repository(os.path.join(self.dir, "repo"))
        os.makedirs(self.repo.root)
        handler = functools.partial(_Quiet, directory=self.repo.root)
        self.server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), handler)
        threading.Thread(target=self.server.serve_forever, daemon=True).start()
        base = "http://127.0.0.1:%d/" % self.server.server_port
        self.patches = [mock.patch.object(serverkit_pip, "PYPI", base + "pypi/"),
                        mock.patch.object(serverkit_pip, "CHAQUOPY", base + "chaquopy/")]
        for p in self.patches:
            p.start()

    def tearDown(self):
        for p in self.patches:
            p.stop()
        self.server.shutdown()
        self.server.server_close()
        if self.site in sys.path:
            sys.path.remove(self.site)
        for name in [m for m in sys.modules if m.startswith("skdemo")]:
            del sys.modules[name]
        for root, _, names in os.walk(self.dir):
            for n in names:
                os.chmod(os.path.join(root, n), 0o644)
        shutil.rmtree(self.dir)

    def install(self, text):
        out = io.StringIO()
        with redirect_stdout(out):
            serverkit_pip.install(text, self.site)
        return out.getvalue()

    def versions(self):
        return {p["name"]: p["version"] for p in json.loads(serverkit_pip.installed(self.site))["installed"]}

    def test_installs_with_dependencies_and_imports(self):
        self.repo.add("skdemo-core", "1.0")
        self.repo.add("skdemo", "2.0", requires=["skdemo-core>=1", 'skdemo-extra; extra == "x"'])
        self.assertIn("Installing skdemo 2.0", self.install("pip install skdemo"))
        self.assertEqual({"skdemo": "2.0", "skdemo-core": "1.0"}, self.versions())
        self.assertEqual("2.0", importlib.import_module("skdemo").VERSION)
        self.assertIn("already installed", self.install("skdemo"))

    def test_a_later_limit_wins_over_the_newest_version(self):
        for v in ("1.0", "2.0"):
            self.repo.add("skdemo-shared", v)
        self.repo.add("skdemo-a", "1.0", requires=["skdemo-shared"])
        self.repo.add("skdemo-b", "1.0", requires=["skdemo-shared<2"])
        self.install("skdemo-a skdemo-b")
        self.assertEqual("1.0", self.versions()["skdemo-shared"])

    def test_takes_the_android_repository_build_that_fits(self):
        self.repo.add("skdemo", "9.0", tag=FOREIGN)
        self.repo.add("skdemo", "1.0", tag=NATIVE, kind="chaquopy", files={
            "skdemo/__init__.py": "", "skdemo/_speed.so": "x", "chaquopy/lib/libdemo.so": "not a library"})
        self.install("skdemo")
        self.assertEqual({"skdemo": "1.0"}, self.versions())
        mode = os.stat(os.path.join(self.site, "skdemo", "_speed.so")).st_mode
        self.assertFalse(mode & stat.S_IWUSR)

    def test_explains_when_nothing_fits(self):
        self.repo.add("skdemo", "1.0", tag=FOREIGN)
        with self.assertRaisesRegex(SystemExit, "no ready-made build"):
            self.install("skdemo")
        with self.assertRaisesRegex(SystemExit, "no package called"):
            self.install("skdemo-missing")
        with self.assertRaisesRegex(SystemExit, "package names only"):
            self.install("--upgrade skdemo")

    def test_rejects_a_damaged_or_unsafe_download(self):
        self.repo.add("skdemo", "1.0", sha="0" * 64)
        with self.assertRaisesRegex(SystemExit, "damaged"):
            self.install("skdemo")
        self.repo.add("skdemo-evil", "1.0", files={"../escaped.txt": "x"})
        with self.assertRaisesRegex(SystemExit, "unsafe"):
            self.install("skdemo-evil")
        self.assertEqual({}, self.versions())
        self.assertFalse(os.path.exists(os.path.join(self.dir, "escaped.txt")))

    def test_keeps_built_in_packages(self):
        self.repo.add("skdemo", "1.0", requires=["packaging<1"])
        with self.assertRaisesRegex(SystemExit, "built in"):
            self.install("skdemo")

    def test_upgrade_and_remove_leave_no_files_behind(self):
        self.repo.add("skdemo", "1.0", files={"skdemo/__init__.py": "", "skdemo/old.py": ""})
        self.repo.add("skdemo-plugin", "1.0", files={"skdemo/plugin.py": ""})
        self.install("skdemo==1.0 skdemo-plugin")
        self.repo.add("skdemo", "2.0")
        self.install("skdemo")
        self.assertFalse(os.path.exists(os.path.join(self.site, "skdemo", "old.py")))
        serverkit_pip.remove("SKDemo", self.site)
        self.assertEqual(["plugin.py"], os.listdir(os.path.join(self.site, "skdemo")))
        serverkit_pip.remove("skdemo-plugin", self.site)
        self.assertEqual([], os.listdir(self.site))

    def test_stopping_halfway_leaves_nothing_half_installed(self):
        self.repo.add("skdemo", "1.0", files={"skdemo/__init__.py": "", "skdemo/more.py": ""})
        real, calls = shutil.move, []

        def move(a, b):
            calls.append(a)
            if len(calls) == 2:
                raise KeyboardInterrupt
            return real(a, b)

        with mock.patch.object(shutil, "move", move), self.assertRaises(KeyboardInterrupt):
            self.install("skdemo")
        self.assertEqual([], os.listdir(self.site))

    def test_runs_on_the_output_screen(self):
        import serverkit_run
        self.repo.add("skdemo", "1.0")
        serverkit_run.install_packages("skdemo", self.site)
        serverkit_run.wait()
        status = json.loads(serverkit_run.status(0))
        self.assertTrue(status["job"])
        self.assertIn("Installing skdemo 1.0", status["text"])
        self.assertIn("[Finished", status["text"])
        serverkit_run.install_packages("skdemo-missing", self.site)
        serverkit_run.wait()
        text = json.loads(serverkit_run.status(0))["text"]
        self.assertIn("no package called", text)
        self.assertIn("[Failed", text)
        self.assertNotIn("Traceback", text)


if __name__ == "__main__":
    unittest.main()
