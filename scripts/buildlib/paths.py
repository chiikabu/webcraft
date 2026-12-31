"""Repository-relative outputs shared by build.py, packaging and local checks."""

import json
from pathlib import Path


def build_dir(version):
    return Path("build") if version == "26.3" else Path("build") / version


def site_dir(version):
    return "site" if version == "26.3" else "site-" + version


_PORT = Path(__file__).resolve().parents[2] / "port_version.json"
_CONFIG = json.loads(_PORT.read_text(encoding="utf-8"))
VERSION = _CONFIG["version"]
ASSET_INDEX = str(_CONFIG["asset_index_id"])
BUILD = build_dir(VERSION)
SITE = site_dir(VERSION)
CLIENT = BUILD / f"client-{VERSION}-patched.jar"
MAVEN = BUILD / "teavm/maven"
UGLIFY = BUILD / "teavm/source/core/node_modules/uglify-js/bin/uglifyjs"
