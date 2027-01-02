"""A small `pip install` that works inside the app.

It only installs ready-made wheels (nothing is compiled on the phone), from two places:
PyPI (pure-Python packages and any that publish Android wheels) and Chaquopy's repository
(Android builds of many packages with C code). Packages go to their own folder, which is
added to the END of sys.path, so the packages built into the app always win.
"""
import ctypes
import glob
import hashlib
import importlib
import importlib.metadata
import json
import os
import re
import shutil
import ssl
import sys
import tempfile
import urllib.error
import urllib.parse
import urllib.request
import zipfile

from packaging.requirements import InvalidRequirement, Requirement
from packaging.specifiers import InvalidSpecifier, SpecifierSet
from packaging.tags import sys_tags
from packaging.utils import InvalidWheelFilename, canonicalize_name, parse_wheel_filename
from packaging.version import Version

PYPI = "https://pypi.org/simple/"
CHAQUOPY = "https://chaquo.com/pypi-13.1/"
BUILT_IN = ("flask", "numpy", "pillow", "packaging", "certifi")
RECORD = "serverkit-files.json"


class Problem(SystemExit):
    """An error explained in a sentence; the output screen shows it without a traceback."""


# ---------------------------------------------------------------- the package folder

def activate(site):
    """Makes installed packages importable. Safe to call again after installing."""
    os.makedirs(site, exist_ok=True)
    if site not in sys.path:
        sys.path.append(site)
    # Shared libraries some Chaquopy packages depend on must be loaded before the package is.
    waiting = sorted(glob.glob(os.path.join(site, "chaquopy", "lib", "*.so*")))
    while waiting:
        failed = []
        for library in waiting:
            try:
                ctypes.CDLL(library, mode=ctypes.RTLD_GLOBAL)
            except OSError:
                failed.append(library)          # may need one of the others first
        if len(failed) == len(waiting):
            break
        waiting = failed
    importlib.invalidate_caches()


def _user_packages(site):
    """name -> (display name, version, dist-info folder) for what is in the package folder."""
    found = {}
    for info in glob.glob(os.path.join(site, "*.dist-info")):
        try:
            dist = importlib.metadata.PathDistribution.at(info)
            name, version = dist.metadata["Name"], dist.version
        except Exception:
            continue
        if name:
            found[canonicalize_name(name)] = (name, version, info)
    return found


def _built_in_version(name, site):
    """The version of a package that ships with the app, or None."""
    try:
        dist = importlib.metadata.distribution(name)
        if str(dist.locate_file("")).startswith(site):
            return None
        return dist.version
    except Exception:
        return None


def installed(site):
    mine = [{"name": n, "version": v} for n, v, _ in _user_packages(site).values()]
    built_in = [{"name": n, "version": v} for n in BUILT_IN if (v := _built_in_version(n, site))]
    return json.dumps({"installed": sorted(mine, key=lambda p: p["name"].lower()), "builtIn": built_in})


# ---------------------------------------------------------------- finding and downloading

def _open(url, accept=None):
    headers = {"User-Agent": "ServerKit-Android"}
    if accept:
        headers["Accept"] = accept
    context = None
    try:
        import certifi
        context = ssl.create_default_context(cafile=certifi.where())
    except Exception:
        pass
    return urllib.request.urlopen(urllib.request.Request(url, headers=headers), timeout=30, context=context)


def _fetch(url, accept=None):
    """The body of a page, or None if it does not exist."""
    try:
        with _open(url, accept) as response:
            return response.read()
    except urllib.error.HTTPError as e:
        if e.code == 404:
            return None
        raise Problem("Could not reach %s (HTTP %d)" % (url, e.code))
    except (urllib.error.URLError, OSError) as e:
        raise Problem("Network problem: %s" % getattr(e, "reason", e))


def _pypi_files(name):
    body = _fetch(PYPI + name + "/", "application/vnd.pypi.simple.v1+json")
    if body is None:
        return []
    return [{"filename": f["filename"], "url": urllib.parse.urljoin(PYPI + name + "/", f["url"]),
             "sha256": f.get("hashes", {}).get("sha256"), "python": f.get("requires-python"),
             "yanked": bool(f.get("yanked"))} for f in json.loads(body)["files"]]


def _chaquopy_files(name):
    page = CHAQUOPY + name + "/"
    try:
        body = _fetch(page)
    except Problem as e:
        print("Warning: the Android package repository is unavailable (%s)" % e)
        return []
    if body is None:
        return []
    files = []
    for href in re.findall(r'href="([^"#]+\.whl)', body.decode("utf-8", "replace")):
        url = urllib.parse.urljoin(page, href)
        filename = urllib.parse.unquote(url.rsplit("/", 1)[1])
        files.append({"filename": filename, "url": url, "sha256": None, "python": None, "yanked": False})
    return files


def _best_wheel(name, wanted, files):
    """The newest version that fits `wanted` and runs on this phone."""
    ranks = {tag: rank for rank, tag in enumerate(sys_tags())}          # lower is better
    python = "%d.%d.%d" % sys.version_info[:3]
    candidates = []
    for f in files:
        try:
            _, version, build, tags = parse_wheel_filename(f["filename"])
        except (InvalidWheelFilename, ValueError):
            continue
        fits = [ranks[t] for t in tags if t in ranks]
        if not fits or f["yanked"]:
            continue
        if f["python"]:
            try:
                if not SpecifierSet(f["python"]).contains(python, prereleases=True):
                    continue
            except InvalidSpecifier:
                pass
        candidates.append((version, -min(fits), build, f))
    # filter() applies the usual rule: pre-releases only if nothing else fits or one was asked for.
    allowed = set(wanted.filter({c[0] for c in candidates}))
    candidates = [c for c in candidates if c[0] in allowed]
    if not candidates:
        return None
    version, _, _, f = max(candidates, key=lambda c: c[:3])
    return dict(f, version=version)


def _download(wheel, folder):
    target = os.path.join(folder, os.path.basename(wheel["filename"]))
    if os.path.exists(target):
        return target
    print("Downloading %s" % wheel["filename"])
    digest = hashlib.sha256()
    try:
        with _open(wheel["url"]) as response, open(target + ".part", "wb") as out:
            while chunk := response.read(64 * 1024):
                digest.update(chunk)
                out.write(chunk)
    except (urllib.error.URLError, OSError) as e:
        raise Problem("Download failed: %s" % getattr(e, "reason", e))
    if wheel["sha256"] and digest.hexdigest() != wheel["sha256"]:
        raise Problem("The download of %s is damaged. Try again." % wheel["filename"])
    os.replace(target + ".part", target)
    return target


def _requirements_of(path):
    with zipfile.ZipFile(path) as wheel:
        for member in wheel.namelist():
            parts = member.split("/")
            if len(parts) == 2 and parts[0].endswith(".dist-info") and parts[1] == "METADATA":
                lines = wheel.read(member).decode("utf-8", "replace").split("\n\n", 1)[0].splitlines()
                return [Requirement(l.split(":", 1)[1].strip()) for l in lines if l.startswith("Requires-Dist:")]
    return []


def _applies(requirement, extras):
    if requirement.marker is None:
        return True
    return any(requirement.marker.evaluate({"extra": extra}) for extra in (extras or {""}))


def _resolve(requested, site, downloads):
    """Decides which wheels to install: a list of (name, version, path)."""
    wanted = {}                     # name -> every version limit seen so far
    mine = _user_packages(site)
    for _attempt in range(10):
        chosen = {}                 # name -> (version, path, extras)
        queue = [(r, None) for r in requested]
        again = False
        while queue and not again:
            requirement, parent = queue.pop(0)
            name = canonicalize_name(requirement.name)
            if requirement.url:
                raise Problem("Installing from a URL is not supported; use the package name.")
            wanted[name] = wanted.get(name, SpecifierSet()) & requirement.specifier
            limit = wanted[name]

            built_in = _built_in_version(name, site)
            if built_in:
                if not limit.contains(built_in, prereleases=True):
                    raise Problem("%s needs %s%s, but the app has %s %s built in."
                                  % (parent or "This", name, limit, name, built_in))
                if parent is None:
                    print("%s %s is already built into the app." % (name, built_in))
                continue

            if name in chosen:
                version, path, extras = chosen[name]
                if not limit.contains(version, prereleases=True):
                    again = True                        # start over with the tighter limit
                elif requirement.extras - extras:
                    extras |= requirement.extras
                    queue += [(r, name) for r in _requirements_of(path) if _applies(r, requirement.extras)]
                continue

            if parent and name in mine and limit.contains(mine[name][1], prereleases=True) \
                    and not requirement.extras:
                continue                                # a dependency that is already good enough

            files = _chaquopy_files(name) + _pypi_files(name)
            if not files:
                raise Problem("There is no package called '%s'." % requirement.name)
            wheel = _best_wheel(name, limit, files)
            if wheel is None:
                note = "" if parent is None else " (%s needs it.)" % parent
                if name == "pydantic-core":
                    note += ' For FastAPI, try: fastapi<0.100 pydantic<2 uvicorn'
                raise Problem("'%s%s' has no ready-made build for this phone.%s" % (name, limit, note))
            if parent is None and name in mine and Version(mine[name][1]) == wheel["version"] \
                    and not requirement.extras:
                print("%s %s is already installed." % (name, mine[name][1]))
                continue
            path = _download(wheel, downloads)
            extras = set(requirement.extras)
            chosen[name] = (wheel["version"], path, extras)
            queue += [(r, name) for r in _requirements_of(path) if _applies(r, extras)]
        if not again:
            return [(name, str(v), path) for name, (v, path, _) in chosen.items()]
    raise Problem("These packages need versions that conflict with each other.")


# ---------------------------------------------------------------- installing and removing

def _unpack(path, staging):
    files = []
    with zipfile.ZipFile(path) as wheel:
        for member in wheel.infolist():
            if member.is_dir():
                continue
            parts = member.filename.split("/")
            if parts[0].endswith(".data"):
                if len(parts) < 3 or parts[1] not in ("purelib", "platlib"):
                    continue                            # command-line scripts, headers
                parts = parts[2:]
            if any(p in ("", ".", "..") or "\\" in p for p in parts):
                raise Problem("The package contains an unsafe file name.")
            target = os.path.join(staging, *parts)
            os.makedirs(os.path.dirname(target), exist_ok=True)
            with wheel.open(member) as source, open(target, "wb") as out:
                shutil.copyfileobj(source, out)
            files.append("/".join(parts))
    return files


def _remove_files(site, info):
    try:
        with open(os.path.join(info, RECORD)) as f:
            files = json.load(f)
    except (OSError, ValueError):
        files = []
    folders = set()
    for relative in files:
        target = os.path.join(site, *relative.split("/"))
        if os.path.isfile(target):
            os.remove(target)
        folder = os.path.dirname(relative)
        while folder:
            folders.add(folder)
            folder = os.path.dirname(folder)
    shutil.rmtree(info, ignore_errors=True)
    for folder in sorted(folders, key=len, reverse=True):       # deepest first
        target = os.path.join(site, *folder.split("/"))
        shutil.rmtree(os.path.join(target, "__pycache__"), ignore_errors=True)
        try:
            os.rmdir(target)
        except OSError:
            pass                                               # shared with another package


def _move_into(site, staging, files):
    """Moves an unpacked wheel into place. If stopped or failing halfway, takes it out again."""
    info = next((os.path.join(site, f.split("/")[0]) for f in files
                 if f.split("/")[0].endswith(".dist-info")), None)
    if info is None:
        raise Problem("This package file is incomplete.")
    try:
        os.makedirs(info, exist_ok=True)
        with open(os.path.join(info, RECORD), "w") as f:       # first, so removal always works
            json.dump(files, f)
        for relative in files:
            target = os.path.join(site, *relative.split("/"))
            os.makedirs(os.path.dirname(target), exist_ok=True)
            if os.path.exists(target):
                os.remove(target)
            shutil.move(os.path.join(staging, *relative.split("/")), target)
            if ".so" in os.path.basename(target):
                os.chmod(target, 0o444)                         # Android wants native code read-only
    except BaseException:
        _remove_files(site, info)
        raise


def install(text, site):
    words = text.split()
    if words[:2] == ["pip", "install"]:
        words = words[2:]
    if not words:
        raise Problem("Type a package name, for example: requests")
    try:
        requested = [Requirement(w) for w in words]
    except InvalidRequirement:
        raise Problem("Type package names only, for example: requests  or  rich==13.9.4")
    os.makedirs(site, exist_ok=True)
    with tempfile.TemporaryDirectory() as work:
        plan = _resolve(requested, site, work)          # everything is downloaded before anything changes
        for name, version, path in plan:
            print("Installing %s %s" % (name, version))
            staging = os.path.join(work, "unpack-" + name)
            files = _unpack(path, staging)
            old = _user_packages(site).get(name)
            if old:
                _remove_files(site, old[2])
            _move_into(site, staging, files)
    activate(site)
    if plan:
        print("Done. If a package was already in use, restart the app to use the new version.")


def remove(name, site):
    found = _user_packages(site).get(canonicalize_name(name))
    if not found:
        raise ValueError("That package is not installed")
    _remove_files(site, found[2])
    importlib.invalidate_caches()
