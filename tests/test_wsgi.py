import json
import os
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "app", "src", "main", "python"))
import serverkit_wsgi as sw  # noqa: E402

APP = '''
import helper
def app(environ, start_response):
    start_response("200 OK", [("Content-Type", "text/plain")])
    path = environ["PATH_INFO"]
    if path == "/big":
        return [b"x" * 700000, b"y" * 700000]
    if path == "/echo":
        return [environ["wsgi.input"].read()]
    if path == "/print":
        print("hello log")
    if path == "/boom":
        raise ValueError("boom")
    return [helper.NAME.encode()]
'''


class BridgeTest(unittest.TestCase):
    def setUp(self):
        self.cwd = os.getcwd()
        self.tmp = tempfile.TemporaryDirectory()

    def tearDown(self):
        sw.unload("a")
        sw.unload("b")
        os.chdir(self.cwd)
        self.tmp.cleanup()

    def make(self, key, name):
        folder = os.path.join(self.tmp.name, key)
        os.makedirs(folder)
        with open(os.path.join(folder, "app.py"), "w") as f:
            f.write(APP)
        with open(os.path.join(folder, "helper.py"), "w") as f:
            f.write("NAME = %r" % name)
        sw.load(key, folder, "app.py", "app")
        return folder

    def get(self, key, path, body_path=""):
        return sw.handle(key, "GET", path, "", json.dumps({}), body_path, "localhost", 8080, "127.0.0.1", self.tmp.name)

    def test_apps_keep_their_own_modules_and_cwd(self):
        self.make("a", "first")
        folder_b = self.make("b", "second")
        self.assertEqual(self.get("a", "/")[3], b"first")
        self.assertEqual(self.get("b", "/")[3], b"second")
        self.assertEqual(os.path.realpath(os.getcwd()), os.path.realpath(folder_b))

    def test_large_response_goes_to_a_file(self):
        self.make("a", "n")
        result = self.get("a", "/big")
        self.assertEqual(result[3], b"")
        self.assertEqual(os.path.getsize(result[4]), 1400000)

    def test_request_body_from_file(self):
        self.make("a", "n")
        path = os.path.join(self.tmp.name, "body")
        with open(path, "wb") as f:
            f.write(b"abc")
        self.assertEqual(self.get("a", "/echo", path)[3], b"abc")

    def test_errors_and_logs(self):
        self.make("a", "n")
        sw.clear_logs()
        self.get("a", "/print")
        self.assertEqual(self.get("a", "/boom")[0], 500)
        self.assertIn("hello log", sw.logs())
        self.assertIn("ValueError: boom", sw.logs())


if __name__ == "__main__":
    unittest.main()
