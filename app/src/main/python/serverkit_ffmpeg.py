"""Small Chaquopy bridge to the native FFmpegKit Android dependency.

User Python apps import this only when they run inside ServerKit:

    import serverkit_ffmpeg
    log = serverkit_ffmpeg.run(["-i", "in.mp4", "-vn", "out.m4a"])
"""

from com.arthenica.ffmpegkit import FFmpegKit, ReturnCode


def run(args):
    """Run FFmpeg with a list of arguments and return its textual output."""
    # Arguments are passed as a list, so spaces, quotes and empty strings arrive unchanged.
    session = FFmpegKit.executeWithArguments([str(a) for a in args])
    code = session.getReturnCode()
    if not ReturnCode.isSuccess(code):
        output = session.getOutput() or ""
        trace = session.getFailStackTrace() or ""
        detail = (output + "\n" + trace).strip()
        raise RuntimeError("Native FFmpeg failed (return code %s).\n%s" % (code, detail[-5000:]))
    return session.getOutput() or ""
