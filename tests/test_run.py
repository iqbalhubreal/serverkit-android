"""Tests for the script runner, on a desktop Python: python3 tests/test_run.py"""
import json
import os
import sys
import tempfile
import threading
import time
import unittest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "app", "src", "main", "python"))
import serverkit_run as runner   # noqa: E402


class RunnerTest(unittest.TestCase):
    def setUp(self):
        self.folder = tempfile.mkdtemp()

    def script(self, code, name="s.py"):
        path = os.path.join(self.folder, name)
        with open(path, "w") as f:
            f.write(code)
        return path

    def status(self):
        return json.loads(runner.status(0))

    def until(self, check, seconds=5):
        end = time.time() + seconds
        while time.time() < end:
            if check():
                return
            time.sleep(0.02)
        self.fail("timed out: %r" % self.status())

    def run_to_end(self, code, args=""):
        runner.start(self.script(code), args)
        self.until(lambda: not self.status()["running"])
        return self.status()["text"]

    def test_print_args_cwd_main_and_local_import(self):
        self.script("VALUE = 7", "helper.py")
        before = os.getcwd()
        text = self.run_to_end(
            "import sys, os, helper\n"
            "if __name__ == '__main__':\n"
            "    print(sys.argv[1:], helper.VALUE, os.path.basename(os.getcwd()))\n", 'a "b c"')
        self.assertIn("['a', 'b c'] 7 %s" % os.path.basename(self.folder), text)
        self.assertIn("[Finished after", text)
        self.assertEqual(os.getcwd(), before)
        self.assertNotIn("helper", sys.modules)

    def test_input(self):
        runner.start(self.script("name = input('Name? ')\nprint('hi', name)"))
        self.until(lambda: self.status()["waiting"])
        self.assertIn("Name? ", self.status()["text"])
        runner.send("Sam")
        self.until(lambda: not self.status()["running"])
        self.assertIn("hi Sam", self.status()["text"])

    def test_threads_print_to_the_script(self):
        text = self.run_to_end(
            "from concurrent.futures import ThreadPoolExecutor\n"
            "import logging\n"
            "with ThreadPoolExecutor(2) as pool: list(pool.map(lambda i: print('job', i), range(3)))\n"
            "logging.warning('careful')\n")
        for part in ("job 0", "job 2", "careful"):
            self.assertIn(part, text)

    def test_errors_and_exit_codes(self):
        text = self.run_to_end("def f():\n    1/0\nf()")
        self.assertIn("ZeroDivisionError", text)
        self.assertIn("[Failed", text)
        self.assertNotIn("runpy", text)
        self.assertIn("SyntaxError", self.run_to_end("def broken(:"))
        self.assertIn("[Exited with code 3", self.run_to_end("import sys; sys.exit(3)"))

    def stop_after_start(self, code):
        runner.start(self.script(code))
        self.until(lambda: "go" in self.status()["text"])
        time.sleep(0.1)
        began = time.time()
        runner.stop()
        self.until(lambda: not self.status()["running"])
        self.assertLess(time.time() - began, 2)
        self.assertIn("[Stopped", self.status()["text"])
        self.assertNotIn("Traceback", self.status()["text"])

    def test_stop_busy_loop(self):
        self.stop_after_start("print('go')\nwhile True: pass")

    def test_stop_long_sleep(self):
        self.stop_after_start("import time\nprint('go')\ntime.sleep(600)")

    def test_stop_waiting_for_input(self):
        self.stop_after_start("print('go')\ninput()")

    def test_only_one_at_a_time_and_output_is_limited(self):
        runner.start(self.script("import time\ntime.sleep(600)"))
        with self.assertRaises(RuntimeError):
            runner.start(self.script("print(1)"))
        runner.stop()
        self.until(lambda: not self.status()["running"])
        self.run_to_end("for i in range(30000): print('x' * 20)")
        result = self.status()
        self.assertLessEqual(len(result["text"]), runner.MAX_OUTPUT)
        self.assertGreater(result["next"], runner.MAX_OUTPUT)
        self.assertEqual(json.loads(runner.status(result["next"]))["text"], "")

    def test_other_threads_are_left_alone(self):
        runner.start(self.script("import time\nprint('go')\ntime.sleep(600)"))
        self.until(lambda: "go" in self.status()["text"])
        other = threading.Thread(target=lambda: print("server line"))
        other.start()
        other.join()
        self.assertNotIn("server line", self.status()["text"])
        runner.stop()
        self.until(lambda: not self.status()["running"])


if __name__ == "__main__":
    unittest.main()
