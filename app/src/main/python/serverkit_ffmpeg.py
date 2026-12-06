"""Small Chaquopy bridge to the native FFmpegKit Android dependency.

This module is imported by user Python apps only when they run inside ServerKit.
It intentionally exposes a narrow synchronous function so the web backend can
keep its existing subprocess fallback on desktop and Termux.
"""

import shlex

from com.arthenica.ffmpegkit import FFmpegKit, ReturnCode


def run(args):
    """Run FFmpeg with a list of arguments and return its textual output."""
    command = " ".join(shlex.quote(str(arg)) for arg in args)
    session = FFmpegKit.execute(command)
    code = session.getReturnCode()
    if not ReturnCode.isSuccess(code):
        output = session.getOutput() or ""
        trace = session.getFailStackTrace() or ""
        detail = (output + "\n" + trace).strip()
        raise RuntimeError("Native FFmpeg failed (return code %s).\n%s" % (code, detail[-5000:]))
    return session.getOutput() or ""
