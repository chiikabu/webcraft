#!/usr/bin/env python3
# minecraft-web by chiikabu (https://github.com/chiikabu)
"""Serve a staged web build the way it should be hosted.

  * Compressed engine. classes263.wasm is 140 MB raw, ~31 MB gzipped, less with Brotli; the server
    worker is another 109 MB. Precompressed .br/.gz siblings are made once (--precompress) and sent
    with Content-Encoding to browsers that accept them. This is the biggest load-time win on a
    real connection; use the same files and headers with any CDN.
  * Share links. /play/<server> and /r/<world> return the game page with link-specific preview
    tags ("Join <server> on Minecraft Web"), so posts on X get a proper card. The page itself then
    rewrites the URL and joins the server (minecraft-web-shell.js).
  * /api/* answers 503 hosting_disabled until world hosting launches (hosting/api.py).

    python3 scripts/serve_minecraft_web.py --precompress            # once per build
    python3 scripts/serve_minecraft_web.py --port 8262 [--origin https://minecraft-web.example]

Python's http.server is fine for testing and small deployments; put a CDN in front for more.
"""
import argparse
import concurrent.futures
import email.utils
import gzip
import hashlib
import html
import http.client
import http.server
import ipaddress
import json
import os
import re
import shutil
import socket
import ssl
import stat
import subprocess
import sys
import tempfile
import threading
import urllib.parse

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from buildlib import artifacts, io_utils, paths, tools
WEB = os.path.join(ROOT, paths.SITE)
STAGE_CACHE = os.path.join(ROOT, paths.BUILD, "stage-cache")
from minecraft_xz import format_experiments_help, parse_experiments
MC_OBJECTS = os.path.join(tools.default_minecraft_dir(), "assets", "objects")
ENCODINGS = ((".br", "br"), (".zst", "zstd"), (".gz", "gzip"))
COMPRESSIBLE = re.compile(r"\.(wasm|js|json|css|html|txt|teadbg|wgsl|pack|snbt03|uhex03)$")
LINK = re.compile(r"^(?P<prefix>/(?:.*/)?)(?P<kind>play|r)/(?P<id>[^/?#]+)/?$")
OBJECT_RE = re.compile(r"^/objects/([0-9a-f]{2})/([0-9a-f]{40})$")
TYPES = {".wasm": "application/wasm", ".js": "text/javascript", ".json": "application/json",
         ".css": "text/css", ".html": "text/html; charset=utf-8", ".png": "image/png",
         ".gz": "application/gzip", ".zst": "application/zstd", ".bin": "application/octet-stream",
         ".pack": "application/octet-stream", ".limg": "application/octet-stream",
         ".snbt03": "application/octet-stream", ".uhex03": "application/octet-stream",
         ".wsc04": "application/octet-stream", ".wsc05": "application/octet-stream",
         ".jar": "application/java-archive", ".zip": "application/zip", ".wgsl": "text/plain; charset=utf-8",
         ".webm": "audio/webm", ".m4a": "audio/mp4"}
LOCAL_CORS_ORIGIN_RE = re.compile(r"^http://(?:localhost|127\.0\.0\.1|\[::1\])(?::\d{1,5})?$", re.IGNORECASE)
MOD_PROXY_ALLOWED_HOSTS = frozenset({
    "github.com",
    "objects.githubusercontent.com",
    "release-assets.githubusercontent.com",
    "raw.githubusercontent.com",
    "cdn.modrinth.com",
    "cdn-raw.modrinth.com",
    "gitlab.com",
    "edge.forgecdn.net",
    "mediafilez.forgecdn.net",
})
MOD_PROXY_MAX_BYTES = 512 * 1024 * 1024
MOD_PROXY_MAX_REDIRECTS = 5
MOD_PROXY_TIMEOUT_S = 30
MOD_PROXY_MAX_URL_LEN = 4096
MOD_PROXY_RANGE_RE = re.compile(r"^bytes=\d+-\d*$")
_MOD_PROXY_SSL_CTX = ssl.create_default_context()


def _validate_proxy_url(raw_url):
    if not isinstance(raw_url, str) or not raw_url:
        raise ValueError("missing_url")
    if len(raw_url) > MOD_PROXY_MAX_URL_LEN:
        raise ValueError("url_too_long")
    if any(ord(ch) <= 0x20 or ord(ch) == 0x7F for ch in raw_url):
        raise ValueError("invalid_url_chars")
    parsed = urllib.parse.urlsplit(raw_url)
    if parsed.scheme.lower() != "https":
        raise ValueError("https_only")
    if parsed.username is not None or parsed.password is not None:
        raise ValueError("credentials_disallowed")
    try:
        port = parsed.port
    except ValueError:
        raise ValueError("invalid_port")
    if port not in (None, 443):
        raise ValueError("port_disallowed")
    host = (parsed.hostname or "").lower()
    raw_host = parsed.netloc.split(":", 1)[0].lower()
    if not host or raw_host != host or host not in MOD_PROXY_ALLOWED_HOSTS:
        raise ValueError("host_not_allowed")
    target = (parsed.path or "/") + (("?" + parsed.query) if parsed.query else "")
    return host, target


def _is_public_ip(ip_str):
    try:
        ip = ipaddress.ip_address(ip_str)
    except ValueError:
        return False
    if isinstance(ip, ipaddress.IPv6Address) and ip.ipv4_mapped is not None:
        ip = ip.ipv4_mapped
    return bool(
        ip.is_global
        and not ip.is_private
        and not ip.is_loopback
        and not ip.is_link_local
        and not ip.is_multicast
        and not ip.is_reserved
        and not ip.is_unspecified
    )


def _resolve_public_ips(host):
    try:
        infos = socket.getaddrinfo(host, 443, type=socket.SOCK_STREAM)
    except OSError as err:
        raise ValueError("dns_failed: %s" % err)
    if not infos:
        raise ValueError("dns_empty")
    seen = set()
    addrs = []
    for family, _, _, _, sockaddr in infos:
        ip_str = sockaddr[0]
        if not _is_public_ip(ip_str):
            raise ValueError("non_public_ip_blocked")
        key = (family, ip_str)
        if key not in seen:
            seen.add(key)
            addrs.append(key)
    # Prefer IPv4 first for consistent Windows/NAT behavior while retaining IPv6 fallback.
    addrs.sort(key=lambda item: 0 if item[0] == socket.AF_INET else 1)
    return addrs


class _PinnedHTTPSConnection(http.client.HTTPSConnection):
    """HTTPSConnection that connects strictly to an already-validated public IP (anti DNS-rebinding)."""

    def __init__(self, host, pinned_ip, pinned_family, timeout=MOD_PROXY_TIMEOUT_S, context=None):
        super().__init__(host, 443, timeout=timeout, context=context or _MOD_PROXY_SSL_CTX)
        self._pinned_ip = pinned_ip
        self._pinned_family = pinned_family

    def connect(self):
        sock = socket.socket(self._pinned_family, socket.SOCK_STREAM)
        sock.settimeout(self.timeout)
        try:
            sock.connect((self._pinned_ip, 443))
            self.sock = self._context.wrap_socket(sock, server_hostname=self.host)
        except Exception:
            try:
                sock.close()
            except OSError:
                pass
            raise


def _proxy_open_upstream(raw_url, method="GET", range_header=None):
    current_url = raw_url
    for hop in range(MOD_PROXY_MAX_REDIRECTS + 1):
        host, target = _validate_proxy_url(current_url)
        addrs = _resolve_public_ips(host)
        req_headers = {
            "Host": host,
            "User-Agent": "webcraft-mod-proxy/1.0",
            "Accept": "*/*",
            "Accept-Encoding": "identity",
            "Connection": "close",
        }
        if range_header and MOD_PROXY_RANGE_RE.match(range_header):
            req_headers["Range"] = range_header
        conn = None
        last_err = None
        for family, ip_str in addrs:
            cand = _PinnedHTTPSConnection(host, ip_str, family, timeout=MOD_PROXY_TIMEOUT_S)
            try:
                cand.request(method, target, headers=req_headers)
                resp = cand.getresponse()
                conn = cand
                break
            except Exception as err:
                last_err = err
                try:
                    cand.close()
                except Exception:
                    pass
        if conn is None:
            raise last_err if last_err is not None else OSError("upstream_connect_failed")
        if resp.status in (301, 302, 303, 307, 308):
            loc = resp.getheader("Location")
            try:
                resp.close()
            finally:
                conn.close()
            if not loc:
                raise ValueError("redirect_missing_location")
            if hop >= MOD_PROXY_MAX_REDIRECTS:
                raise ValueError("too_many_redirects")
            current_url = urllib.parse.urljoin(current_url, loc.strip())
            continue
        return conn, resp
    raise ValueError("too_many_redirects")

def _find_ffmpeg():
    exe = "ffmpeg.exe" if os.name == "nt" else "ffmpeg"
    for cand in (
        os.environ.get("FFMPEG"),
        shutil.which("ffmpeg"),
        os.path.join(os.path.expanduser("~"), ".local", "bin", exe),
    ):
        if not cand:
            continue
        resolved = shutil.which(cand) or cand
        if os.path.isfile(resolved):
            return os.path.abspath(resolved)
    return None

def _exp_audio_spec(experiments):
    exp_set = set(experiments or ())
    if "ultra-audio" in exp_set:
        return {
            "tag": "ultra-audio",
            "profile": "opus8k-voip-webm",
            "ext": ".webm",
            "mime": "audio/webm",
            "ff_args": ["-c:a", "libopus", "-ac", "1", "-b:a", "8k", "-vbr", "on",
                        "-compression_level", "10", "-application", "voip", "-f", "webm"],
            "valid": lambda d: d[:4] == b"\x1a\x45\xdf\xa3",
        }
    if "super-compressed-audio" in exp_set:
        return {
            "tag": "super-compressed-audio",
            "profile": "opus16k-audio-webm",
            "ext": ".webm",
            "mime": "audio/webm",
            "ff_args": ["-c:a", "libopus", "-ac", "1", "-b:a", "16k", "-vbr", "on",
                        "-compression_level", "10", "-application", "audio", "-f", "webm"],
            "valid": lambda d: d[:4] == b"\x1a\x45\xdf\xa3",
        }
    if "aac-audio" in exp_set:
        return {
            "tag": "aac-audio",
            "profile": "aac24k-m4a",
            "ext": ".m4a",
            "mime": "audio/mp4",
            "ff_args": ["-c:a", "aac", "-ac", "1", "-b:a", "24k", "-movflags", "+faststart", "-f", "ipod"],
            "valid": lambda d: len(d) >= 8 and d[4:8] == b"ftyp",
        }
    return None

def _load_sfx_shas(web_dir):
    idx_path = os.path.join(web_dir, "sounds_index.json")
    if not os.path.isfile(idx_path):
        return set()
    try:
        with open(idx_path, "r", encoding="utf-8") as handle:
            sounds = json.load(handle)
        return {sha for name, sha in sounds.items() if "/music/" not in name and "/records/" not in name}
    except Exception:
        return set()

_AUDIO_LOCKS_GUARD = threading.Lock()
_AUDIO_LOCKS = {}

def _transcode_cached_sfx(sha, web_dir, spec, ffmpeg, staged_audio_tag=None):
    cache_dir = os.path.join(STAGE_CACHE, "exp-audio-" + spec["profile"])
    cfile = os.path.join(cache_dir, sha + spec["ext"])
    with _AUDIO_LOCKS_GUARD:
        lock = _AUDIO_LOCKS.get(sha)
        if lock is None:
            lock = threading.Lock()
            _AUDIO_LOCKS[sha] = lock
    with lock:
        src = os.path.join(web_dir, "objects", sha[:2], sha)
        if not os.path.isfile(src):
            src = os.path.join(MC_OBJECTS, sha[:2], sha)
        try:
            with open(cfile, "rb") as handle:
                fresh = (not os.path.isfile(src)
                         or os.fstat(handle.fileno()).st_mtime_ns >= os.stat(src).st_mtime_ns)
                if fresh and spec["valid"](handle.read(16)):
                    return cfile
        except OSError:
            pass
        if not os.path.isfile(src):
            return None
        if staged_audio_tag is None or staged_audio_tag == spec["tag"]:
            try:
                with open(src, "rb") as handle:
                    shead = handle.read(16)
                if spec["valid"](shead):
                    # Already in target experimental audio format (e.g., site staged with matching --experiment);
                    # serve directly even when ffmpeg is not installed.
                    return src
            except OSError:
                pass
        if not ffmpeg:
            return None
        os.makedirs(cache_dir, exist_ok=True)
        with tempfile.NamedTemporaryFile(suffix=spec["ext"], delete=False) as tf:
            tmp_p = tf.name
        try:
            proc = subprocess.run(
                [ffmpeg, "-y", "-v", "error", "-i", src, "-vn", "-sn", "-map_metadata", "-1", *spec["ff_args"], tmp_p],
                stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=60,
            )
            if proc.returncode != 0 or not os.path.isfile(tmp_p):
                return None
            with open(tmp_p, "rb") as handle:
                data = handle.read()
            if not spec["valid"](data):
                return None
            part = "%s.%d.part" % (cfile, os.getpid())
            with open(part, "wb") as handle:
                handle.write(data)
            os.replace(part, cfile)
            return cfile
        except (OSError, subprocess.SubprocessError):
            return None
        finally:
            try:
                os.unlink(tmp_p)
            except OSError:
                pass

def _zstd_packer():
    try:
        import zstandard
        local = threading.local()
        def pack_zstd(data):
            cctx = getattr(local, "cctx", None)
            if cctx is None:
                cctx = zstandard.ZstdCompressor(level=19)
                local.cctx = cctx
            return cctx.compress(data)
        return pack_zstd
    except ImportError:
        pass
    try:
        from compression import zstd as stdlib_zstd
        return lambda d: stdlib_zstd.compress(d, level=19)
    except ImportError:
        pass
    zstd_bin = shutil.which("zstd")
    if zstd_bin:
        def pack_cli(data):
            proc = subprocess.run([zstd_bin, "-19", "-c"], input=data, capture_output=True, check=True)
            return proc.stdout
        return pack_cli
    return None

def _find_7z():
    found = shutil.which("7z")
    if found:
        return found
    for cand in (r"C:\Program Files\7-Zip\7z.exe", r"C:\Program Files (x86)\7-Zip\7z.exe"):
        if os.path.isfile(cand):
            return cand
    return None

def gzip_best(data, min_7z_bytes=1000000):
    sevenz = _find_7z() if len(data) >= min_7z_bytes else None
    if sevenz:
        try:
            with tempfile.TemporaryDirectory(prefix="mcw-gz-") as td:
                inp = os.path.join(td, "in.bin")
                out = os.path.join(td, "out.gz")
                with open(inp, "wb") as f:
                    f.write(data)
                # 7-Zip stores the source mtime in the gzip header.
                os.utime(inp, (0, 0))
                subprocess.run(
                    [sevenz, "a", "-tgzip", "-mx=9", "-mfb=258", "-mpass=15", out, inp],
                    stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=300, check=True,
                )
                with open(out, "rb") as f:
                    gz_bytes = f.read()
                if gzip.decompress(gz_bytes) != data:
                    raise ValueError("7-Zip gzip round trip failed")
                if len(gz_bytes) < len(data):
                    return gz_bytes
        except (OSError, subprocess.SubprocessError, ValueError):
            pass
    return gzip.compress(data, 9, mtime=0)

def compression_plan(suffix, quality=11):
    if suffix == ".gz":
        return gzip_best, [9, 1000000, 258, 15, artifacts.seven_zip(_find_7z())]
    if suffix == ".br":
        try:
            import brotli
        except ImportError:
            return None, None
        return (lambda data: brotli.compress(data, quality=quality, lgwin=24)), [
            quality, 24, brotli.__version__, artifacts.executable(brotli.__file__),
            artifacts.executable(getattr(sys.modules.get("_brotli"), "__file__", None)),
        ]
    if suffix == ".zst":
        pack = _zstd_packer()
        if not pack:
            return None, None
        modules = [sys.modules.get(name) for name in
                   ("zstandard", "zstandard.backend_c", "compression.zstd", "_zstd")]
        return pack, [19, artifacts.executable(shutil.which("zstd")),
                      [(getattr(m, "__version__", ""), artifacts.executable(m.__file__)) for m in modules if m]]
    raise ValueError("unknown compression: " + suffix)


def compress_cached(data, suffix, plan, cache_dir, *, report=False, digest=None):
    pack, options = plan
    if pack is None:
        return None
    if cache_dir is None:
        return pack(data)
    entry = artifacts.Entry(cache_dir, "http" + suffix, [
        "http-codec-v1", digest or io_utils.bytes_sha256(data), options,
    ])
    return entry.blob(lambda: pack(data), report=report)


def precompress(web, brotli_quality=11, max_workers=None, *, cache_dir=None, seeded=(), only=None):
    packers = [(suffix, compression_plan(suffix, brotli_quality)) for suffix, _ in ENCODINGS]
    root_abs = os.path.abspath(web)
    skip_root_meta = {"sounds.json", "pipelines.json", "version.json"}
    jobs = []
    folders = [(web, [], only)] if only is not None else os.walk(web, followlinks=False)
    for folder, subdirs, files in folders:
        is_root = os.path.abspath(folder) == root_abs
        if is_root and "objects" in subdirs:
            subdirs.remove("objects")  # SHA-named loose objects have no compressible extension.
        for name in files:
            if is_root and name in skip_root_meta:
                continue
            path = os.path.join(folder, name)
            if not COMPRESSIBLE.search(name):
                continue
            try:
                st = os.stat(path)
            except OSError:
                continue
            if st.st_size < 1024:
                continue
            formats = [(suffix, plan) for suffix, plan in packers
                       if plan[0] is not None and not (is_root and name + suffix in seeded)]
            if formats:
                jobs.append((st.st_size, path, formats))
    if not jobs:
        return
    jobs.sort(key=lambda job: (-job[0], job[1]))
    default_workers = min(sum(len(job[2]) for job in jobs), max(2, min(os.cpu_count() or 4, 8)))
    if any(size >= 1000000 for size, _, _ in jobs):
        default_workers = min(default_workers, 2)
    workers = max_workers or default_workers

    def encode(path, data, digest, suffix, plan):
        out = path + suffix
        packed = compress_cached(data, suffix, plan, cache_dir, report=os.path.relpath(out, web), digest=digest)
        io_utils.write_bytes_atomic(out, packed)
        if cache_dir is None:
            print("  %-60s %8.1f MB -> %6.1f MB %s" % (
                os.path.relpath(path, web), len(data) / 1e6, len(packed) / 1e6, suffix), flush=True)

    # Share one immutable snapshot across codecs. Bound the queued snapshots
    # without serializing a large file's Brotli, gzip and Zstd work.
    with concurrent.futures.ThreadPoolExecutor(max_workers=workers) as pool:
        pending = set()
        for _, path, formats in jobs:
            if len(pending) >= workers:
                done, pending = concurrent.futures.wait(pending, return_when=concurrent.futures.FIRST_COMPLETED)
                for future in done:
                    future.result()
            with open(path, "rb") as handle:
                data = handle.read()
            digest = io_utils.bytes_sha256(data) if cache_dir is not None else None
            for suffix, plan in formats:
                pending.add(pool.submit(encode, path, data, digest, suffix, plan))
        for future in pending:
            future.result()


def _encoded_sibling(local, accepted, *, shard=False):
    try:
        raw = os.stat(local)
    except FileNotFoundError:
        if not shard:
            return None
        raw = None
    except OSError:
        return None
    if raw and not stat.S_ISREG(raw.st_mode):
        return None
    for suffix, encoding in ENCODINGS:
        if encoding not in accepted:
            continue
        packed = local + suffix
        try:
            st = os.stat(packed)
        except OSError:
            continue
        if not stat.S_ISREG(st.st_mode):
            continue
        if raw and (st.st_mtime_ns < raw.st_mtime_ns or (not shard and st.st_size >= raw.st_size)):
            continue
        if raw and encoding == "gzip" and not _sibling_matches_raw(local, packed, encoding):
            continue
        return packed, encoding, st, (raw or st).st_mtime
    return None


def link_meta(page, kind, ident, origin, prefix):
    ident = urllib.parse.unquote(ident)[:200]
    title = ("Join %s on Minecraft Web" % ident) if kind == "play" else "Join this Minecraft Web world"
    description = "Open the link and you're in: Minecraft in your browser, no download."
    url = origin + prefix + kind + "/" + urllib.parse.quote(ident, safe="")
    image = origin + prefix + "minecraft-web-card.png"
    swaps = {
        r'(<meta property="og:title" content=")[^"]*'.encode(): title,
        r'(<meta name="twitter:title" content=")[^"]*'.encode(): title,
        r'(<meta property="og:description" content=")[^"]*'.encode(): description,
        r'(<meta name="twitter:description" content=")[^"]*'.encode(): description,
        r'(<meta property="og:image" content=")[^"]*'.encode(): image,
        r'(<meta name="twitter:image" content=")[^"]*'.encode(): image,
    }
    for pattern, value in swaps.items():
        page = re.sub(pattern, lambda m: m.group(1) + html.escape(value, quote=True).encode(), page, count=1)

    head = b'<head>\n\t<base href="%s" />\n\t<meta property="og:url" content="%s" />' % (
        html.escape(prefix, quote=True).encode(), html.escape(url, quote=True).encode())
    return page.replace(b"<head>", head, 1)


_INDEX_CACHE_LOCK = threading.Lock()
_INDEX_CACHE = {}
_INDEX_MAX_VARIANTS = 32
_SIBLING_VALIDATION_CACHE = {}
_SIBLING_VALIDATION_LIMIT = 256
_BROTLI_MOD = None
_BROTLI_PROBED = False
_ZSTD_FN = None
_ZSTD_PROBED = False


def _decode_sibling_for_validation(packed, encoding):
    if encoding == "gzip":
        try:
            return gzip.decompress(packed)
        except (OSError, EOFError):
            return False
    if encoding == "br":
        try:
            import brotli
            return brotli.decompress(packed)
        except ImportError:
            return None
        except Exception:
            return False
    if encoding == "zstd":
        try:
            import zstandard
            return zstandard.ZstdDecompressor().decompress(packed)
        except ImportError:
            return None
        except Exception:
            return False
    return False


def _sibling_matches_raw(local, packed_path, encoding, raw=None):
    try:
        raw_stat = os.stat(local)
        packed_stat = os.stat(packed_path)
    except OSError:
        return False
    key = (local, raw_stat.st_mtime_ns, raw_stat.st_size, raw_stat.st_ino,
           raw_stat.st_ctime_ns, packed_path, packed_stat.st_mtime_ns,
           packed_stat.st_size, packed_stat.st_ino, packed_stat.st_ctime_ns,
           encoding)
    with _INDEX_CACHE_LOCK:
        cached = _SIBLING_VALIDATION_CACHE.get(key)
    if cached is not None:
        return cached
    if raw is None:
        try:
            with open(local, "rb") as handle:
                raw = handle.read()
        except OSError:
            return False
    try:
        with open(packed_path, "rb") as handle:
            packed = handle.read()
    except OSError:
        return False
    decoded = _decode_sibling_for_validation(packed, encoding)
    valid = True if decoded is None else decoded == raw
    with _INDEX_CACHE_LOCK:
        cached = _SIBLING_VALIDATION_CACHE.get(key)
        if cached is not None:
            return cached
        if len(_SIBLING_VALIDATION_CACHE) >= _SIBLING_VALIDATION_LIMIT:
            _SIBLING_VALIDATION_CACHE.pop(next(iter(_SIBLING_VALIDATION_CACHE)))
        _SIBLING_VALIDATION_CACHE[key] = valid
    return valid


def _compress_index_variant(data, encoding):
    global _BROTLI_MOD, _BROTLI_PROBED, _ZSTD_FN, _ZSTD_PROBED
    if len(data) < 1024:
        return None
    if encoding == "gzip":
        return gzip.compress(data, 6, mtime=0)
    if encoding == "br":
        if not _BROTLI_PROBED:
            try:
                import brotli as _br_mod
                _BROTLI_MOD = _br_mod
            except ImportError:
                _BROTLI_MOD = None
            _BROTLI_PROBED = True
        if _BROTLI_MOD is not None:
            try:
                return _BROTLI_MOD.compress(data, quality=6)
            except Exception:
                return None
        return None
    if encoding == "zstd":
        if not _ZSTD_PROBED:
            _ZSTD_FN = _zstd_packer()
            _ZSTD_PROBED = True
        if _ZSTD_FN is not None:
            try:
                return _ZSTD_FN(data)
            except Exception:
                return None
        return None
    return None


def _apply_experiments_meta(page, experiments):
    if not experiments:
        return page
    def _merge_exp(m):
        existing = [t.strip() for t in m.group(2).decode("utf-8", "replace").split(",") if t.strip()]
        merged = list(existing)
        for tag in experiments:
            if tag not in merged:
                merged.append(tag)
        return m.group(1) + ",".join(merged).encode("ascii") + m.group(3)
    if b'name="webcraft-experiments"' in page:
        return re.sub(rb'(<meta\s+name="webcraft-experiments"\s+content=")([^"]*)(")', _merge_exp, page, count=1)
    tag_el = ('<meta name="webcraft-experiments" content="%s" />\n' % ",".join(experiments)).encode("ascii")
    return page.replace(b"</head>", tag_el + b"</head>", 1)


def _index_sibling_stat_key(index_path):
    siblings = []
    for suffix, _ in ENCODINGS:
        try:
            st = os.stat(index_path + suffix)
        except OSError:
            siblings.append(None)
            continue
        siblings.append((st.st_mtime_ns, st.st_size, st.st_ino, st.st_ctime_ns))
    return tuple(siblings)


def _get_cached_index(index_path):
    st = os.stat(index_path)
    stat_key = (st.st_mtime_ns, st.st_size, st.st_ino, st.st_ctime_ns,
                _index_sibling_stat_key(index_path))
    with _INDEX_CACHE_LOCK:
        cached = _INDEX_CACHE.get(index_path)
        if cached is not None and cached["stat_key"] == stat_key:
            return cached
    with open(index_path, "rb") as handle:
        raw = handle.read()
    siblings = {}
    for suffix, enc in ENCODINGS:
        sib = index_path + suffix
        try:
            sst = os.stat(sib)
            if stat.S_ISREG(sst.st_mode) and sst.st_mtime_ns >= st.st_mtime_ns and sst.st_size < len(raw):
                with open(sib, "rb") as sh:
                    packed = sh.read()
                if _sibling_matches_raw(index_path, sib, enc, raw):
                    siblings[enc] = packed
        except OSError:
            pass
    entry = {
        "stat_key": stat_key,
        "mtime_ns": st.st_mtime_ns,
        "size": st.st_size,
        "stamp": email.utils.formatdate(st.st_mtime, usegmt=True),
        "raw": raw,
        "has_card_rel": b'content="minecraft-web-card.png"' in raw,
        "siblings": siblings,
        "variants": {},
    }
    with _INDEX_CACHE_LOCK:
        _INDEX_CACHE[index_path] = entry
    return entry


def _get_index_variant(entry, link, origin, experiments):
    exps_key = tuple(experiments or ())
    if link is not None:
        page = link_meta(entry["raw"], link.group("kind"), link.group("id"), origin, link.group("prefix"))
        page = _apply_experiments_meta(page, exps_key)
        return {
            "raw": page,
            "etag_base": hashlib.sha256(page).hexdigest()[:16],
            "encoded": {},
            "unmodified": False,
            "cacheable": False,
        }
    origin_key = origin if entry["has_card_rel"] else None
    vkey = (origin_key, exps_key)
    with _INDEX_CACHE_LOCK:
        variant = entry["variants"].get(vkey)
        if variant is not None:
            return variant
    page = entry["raw"]
    if origin_key is not None:
        page = page.replace(b'content="minecraft-web-card.png"', b'content="%s/minecraft-web-card.png"' % origin_key.encode())
    page = _apply_experiments_meta(page, exps_key)
    unmodified = (page == entry["raw"])
    encoded = dict(entry["siblings"]) if unmodified else {}
    etag_base = ("%x-%x" % (entry["mtime_ns"], entry["size"])) if unmodified else hashlib.sha256(page).hexdigest()[:16]
    variant = {
        "raw": page,
        "etag_base": etag_base,
        "encoded": encoded,
        "unmodified": unmodified,
        "cacheable": True,
    }
    with _INDEX_CACHE_LOCK:
        if len(entry["variants"]) >= _INDEX_MAX_VARIANTS:
            entry["variants"].clear()
        entry["variants"][vkey] = variant
    return variant


def _select_variant_body(variant, accepted):
    raw = variant["raw"]
    with _INDEX_CACHE_LOCK:
        for _, enc in ENCODINGS:
            if enc in accepted:
                blob = variant["encoded"].get(enc)
                if blob is not None and len(blob) < len(raw):
                    return blob, enc
    for _, enc in ENCODINGS:
        if enc not in accepted:
            continue
        blob = _compress_index_variant(raw, enc)
        if blob is not None and len(blob) < len(raw):
            if variant["cacheable"]:
                with _INDEX_CACHE_LOCK:
                    variant["encoded"][enc] = blob
            return blob, enc
        if variant["cacheable"]:
            with _INDEX_CACHE_LOCK:
                variant["encoded"].setdefault(enc, None)
    return raw, None


class Handler(http.server.SimpleHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    quiet = False
    origin = None
    experiments = ()
    audio_spec = None
    staged_audio_tag = None
    sfx_shas = set()
    ffmpeg_path = None
    coop_coep = None

    def __init__(self, *args, **kwargs):
        super().__init__(*args, directory=WEB, **kwargs)

    def send_response(self, code, message=None):
        self._status_code = code
        super().send_response(code, message)

    def public_origin(self):
        if self.origin:
            return self.origin
        host = re.sub(r"[^A-Za-z0-9.:\[\]-]", "", self.headers.get("Host", "localhost"))
        return "http://" + host

    def end_headers(self):
        req_parts = urllib.parse.urlsplit(getattr(self, "path", "") or "")
        req_path = req_parts.path
        has_cc = any(
            h.lower().startswith(b"cache-control:")
            for h in getattr(self, "_headers_buffer", ())
        )
        if not has_cc:
            status = getattr(self, "_status_code", 200)
            qs = urllib.parse.parse_qs(req_parts.query, keep_blank_values=False) if req_parts.query else {}
            has_version_q = bool(qs.get("v"))
            if req_path == "/__mod_proxy" or req_path.startswith("/api/"):
                self.send_header("Cache-Control", "no-store")
            elif (
                req_path in ("/", "/index.html", "/shard_meta.json", "/webcraft-version.json", "/wasm-profiles.json")
                or LINK.match(req_path)
                or (req_path.startswith("/objects/") and self.audio_spec)
            ):
                self.send_header("Cache-Control", "no-cache")
            elif status in (200, 304) and (req_path.startswith("/objects/") or has_version_q):
                self.send_header("Cache-Control", "public, max-age=31536000, immutable")
            else:
                self.send_header("Cache-Control", "no-cache")
        if self.coop_coep:
            self.send_header("Cross-Origin-Opener-Policy", "same-origin")
            self.send_header("Cross-Origin-Embedder-Policy", self.coop_coep)
            corp = "cross-origin" if (req_path == "/__mod_proxy" or req_path.startswith("/api/")) else "same-origin"
            self.send_header("Cross-Origin-Resource-Policy", corp)
        self.send_header("X-Content-Type-Options", "nosniff")
        super().end_headers()

    def guess_type(self, path):
        return TYPES.get(os.path.splitext(path)[1], super().guess_type(path))

    def _send_mod_cors(self):
        origin = self.headers.get("Origin", "")
        if origin and LOCAL_CORS_ORIGIN_RE.match(origin):
            self.send_header("Access-Control-Allow-Origin", origin)
            self.send_header("Vary", "Origin")
            self.send_header("Access-Control-Allow-Methods", "GET, HEAD, OPTIONS")
            self.send_header("Access-Control-Allow-Headers", "Content-Type, X-Mod-Filename, Range")
            self.send_header("Access-Control-Expose-Headers", "Content-Length, Content-Range, Content-Type, Accept-Ranges")
            self.send_header("Access-Control-Max-Age", "600")

    def do_OPTIONS(self):
        path = urllib.parse.urlsplit(self.path).path
        if path == "/__mod_proxy" or path == "/api/mods" or path.startswith("/api/mods/"):
            self.send_response(204)
            self._send_mod_cors()
            self.send_header("Content-Length", "0")
            self.end_headers()
            return None
        self.send_error(405)
        return None

    def handle_mod_proxy(self, head_only=False):
        origin = self.headers.get("Origin", "")
        if origin and not LOCAL_CORS_ORIGIN_RE.match(origin) and origin.lower() != self.public_origin().lower():
            return self.json(403, {"error": "forbidden_origin"}, cors=False, head_only=head_only)
        parts = urllib.parse.urlsplit(self.path)
        qs = urllib.parse.parse_qs(parts.query, keep_blank_values=True)
        ping_vals = qs.get("ping")
        if ping_vals and ping_vals[0] not in ("", "0", "false"):
            return self.json(200, {"ok": True, "maxBytes": MOD_PROXY_MAX_BYTES}, cors=True, head_only=head_only)
        url_vals = qs.get("url")
        raw_url = url_vals[0] if url_vals else ""
        if not raw_url:
            return self.json(400, {"error": "missing_url"}, cors=True, head_only=head_only)
        raw_range = (self.headers.get("Range") or "").strip()
        safe_range = raw_range if MOD_PROXY_RANGE_RE.match(raw_range) else None
        try:
            conn, resp = _proxy_open_upstream(raw_url, method=("HEAD" if head_only else "GET"), range_header=safe_range)
        except ValueError as err:
            return self.json(403, {"error": str(err)}, cors=True, head_only=head_only)
        except (OSError, http.client.HTTPException, ssl.SSLError):
            return self.json(502, {"error": "upstream_error"}, cors=True, head_only=head_only)
        try:
            cl_raw = resp.getheader("Content-Length")
            cl_val = None
            if cl_raw is not None:
                try:
                    cl_parsed = int(cl_raw.strip())
                    if cl_parsed >= 0:
                        cl_val = cl_parsed
                except ValueError:
                    cl_val = None
            if cl_val is not None and cl_val > MOD_PROXY_MAX_BYTES:
                return self.json(413, {"error": "payload_too_large", "maxBytes": MOD_PROXY_MAX_BYTES}, cors=True, head_only=head_only)
            self.send_response(resp.status)
            self._send_mod_cors()
            # Never echo upstream Content-Type (prevents same-origin reflected HTML/SVG XSS on github/gitlab URLs).
            self.send_header("Content-Type", "application/octet-stream")
            self.send_header("Content-Disposition", "attachment")
            self.send_header("Content-Security-Policy", "default-src 'none'; sandbox")
            if cl_val is not None:
                self.send_header("Content-Length", str(cl_val))
            elif not head_only:
                self.send_header("Connection", "close")
                self.close_connection = True
            if resp.status == 206:
                cr = re.sub(r"[\r\n]", "", resp.getheader("Content-Range") or "").strip()
                if cr:
                    self.send_header("Content-Range", cr)
            ar = re.sub(r"[\r\n]", "", resp.getheader("Accept-Ranges") or "").strip()
            if ar.lower() == "bytes":
                self.send_header("Accept-Ranges", "bytes")
            self.end_headers()
            if not head_only:
                written = 0
                while True:
                    chunk = resp.read(65536)
                    if not chunk:
                        break
                    if written + len(chunk) > MOD_PROXY_MAX_BYTES:
                        self.close_connection = True
                        break
                    try:
                        self.wfile.write(chunk)
                    except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError):
                        self.close_connection = True
                        break
                    written += len(chunk)
        finally:
            try:
                resp.close()
            except Exception:
                pass
            try:
                conn.close()
            except Exception:
                pass
        return None

    def send_experiment_audio(self, path, head_only=False):
        spec = self.audio_spec
        if not spec or not self.sfx_shas:
            return False
        m = OBJECT_RE.match(path)
        if not m or m.group(1) != m.group(2)[:2]:
            return False
        sha = m.group(2)
        if sha not in self.sfx_shas:
            return False
        cfile = _transcode_cached_sfx(sha, WEB, spec, self.ffmpeg_path, staged_audio_tag=self.staged_audio_tag)
        if not cfile:
            return False
        try:
            st = os.stat(cfile)
        except OSError:
            return False
        etag = self._etag(st, spec["profile"])
        stamp = email.utils.formatdate(st.st_mtime, usegmt=True)
        inm = self.headers.get("If-None-Match")
        if self._if_none_match(etag) or (not inm and self.headers.get("If-Modified-Since") == stamp):
            self.send_response(304)
            self.send_header("ETag", etag)
            self.send_header("Last-Modified", stamp)
            self.end_headers()
            return True
        self.send_response(200)
        self.send_header("Content-Type", spec["mime"])
        self.send_header("Content-Length", str(st.st_size))
        self.send_header("Last-Modified", stamp)
        self.send_header("ETag", etag)
        self.send_header("X-Webcraft-Audio-Experiment", spec["profile"])
        self.end_headers()
        if not head_only:
            self._stream_file(cfile)
        return True

    def do_HEAD(self):
        path = urllib.parse.urlsplit(self.path).path
        if path == "/__mod_proxy":
            return self.handle_mod_proxy(head_only=True)
        link = LINK.match(path)
        if link:
            return self.share_page(link, head_only=True)
        if path in ("/", "/index.html"):
            return self.share_page(None, head_only=True)
        if path == "/shard_meta.json" and self.send_shard_meta(head_only=True):
            return None
        if self.send_experiment_audio(path, head_only=True):
            return None
        if self.send_encoded(path, head_only=True):
            return None
        if self.send_static_etag(path, head_only=True):
            return None
        return super().do_HEAD()

    def do_GET(self):
        path = urllib.parse.urlsplit(self.path).path
        if path == "/__mod_proxy":
            return self.handle_mod_proxy(head_only=False)
        if path == "/api/mods/status":
            return self.json(200, {"available": False, "offlineTranslator": True, "mode": "offline"}, cors=True)
        if path == "/api/experiments":
            return self.json(200, {
                "experiments": list(self.experiments or ()),
                "audioProfile": self.audio_spec["profile"] if self.audio_spec else None,
            }, cors=True)
        if path == "/wasm-profiles.json" and not os.path.isfile(self.translate_path(path)):
            return self.json(200, {"profiles": [{"id": "vanilla", "name": "vanilla", "clientWasm": "wasm-gc/classes263.wasm"}]})
        if path.startswith("/api/"):
            return self.json(503, {"error": "hosting_disabled"})
        link = LINK.match(path)
        if link:
            return self.share_page(link)
        if path in ("/", "/index.html"):
            return self.share_page(None)
        if path == "/shard_meta.json" and self.send_shard_meta(head_only=False):
            return None
        if self.send_experiment_audio(path):
            return None
        if self.send_encoded(path):
            return None
        if self.send_static_etag(path):
            return None
        return super().do_GET()

    def _etag(self, st, encoding=None):
        suffix = ("-" + encoding) if encoding else ""
        return '"%x-%x%s"' % (st.st_mtime_ns, st.st_size, suffix)

    def _if_none_match(self, etag):
        raw = self.headers.get("If-None-Match")
        if not raw:
            return False
        target = etag[2:] if etag.startswith("W/") else etag
        for token in raw.split(","):
            t = token.strip()
            if t == "*":
                return True
            if t.startswith("W/"):
                t = t[2:]
            if t == target:
                return True
        return False

    def _accepted_encodings(self):
        accept = self.headers.get("Accept-Encoding", "")
        out = set()
        for part in accept.split(","):
            segs = [s.strip().lower() for s in part.split(";")]
            enc = segs[0]
            if not enc:
                continue
            q = 1.0
            for s in segs[1:]:
                if s.startswith("q="):
                    try:
                        q = float(s[2:])
                    except ValueError:
                        q = 0.0
            if q > 0:
                out.add(enc)
        return out

    def _stream_file(self, path):
        with open(path, "rb") as handle:
            while True:
                chunk = handle.read(1 << 20)
                if not chunk:
                    break
                self.wfile.write(chunk)

    def send_static_etag(self, path, head_only=False):
        local = self.translate_path(path)
        if not os.path.isfile(local):
            return False
        st = os.stat(local)
        etag = self._etag(st)
        stamp = email.utils.formatdate(st.st_mtime, usegmt=True)
        inm = self.headers.get("If-None-Match")
        if self._if_none_match(etag) or (not inm and self.headers.get("If-Modified-Since") == stamp):
            self.send_response(304)
            self.send_header("ETag", etag)
            self.send_header("Last-Modified", stamp)
            if COMPRESSIBLE.search(local):
                self.send_header("Vary", "Accept-Encoding")
            self.end_headers()
            return True
        self.send_response(200)
        self.send_header("Content-Type", self.guess_type(local))
        self.send_header("Content-Length", str(st.st_size))
        self.send_header("Last-Modified", stamp)
        self.send_header("ETag", etag)
        if COMPRESSIBLE.search(local):
            self.send_header("Vary", "Accept-Encoding")
        self.end_headers()
        if not head_only:
            self._stream_file(local)
        return True

    def json(self, status, data, cors=False, head_only=False):
        body = json.dumps(data).encode()
        self.send_response(status)
        if cors:
            self._send_mod_cors()
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        if not head_only:
            self.wfile.write(body)

    def share_page(self, link, head_only=False):
        index_path = os.path.join(WEB, "index.html")
        try:
            entry = _get_cached_index(index_path)
        except OSError:
            self.send_error(404)
            return None
        origin = self.public_origin() if (link or entry["has_card_rel"]) else None
        variant = _get_index_variant(entry, link, origin, self.experiments)
        accepted = self._accepted_encodings()
        body, enc = _select_variant_body(variant, accepted)
        etag = '"%s%s"' % (variant["etag_base"], ("-" + enc) if enc else "")
        stamp = entry["stamp"]
        inm = self.headers.get("If-None-Match")
        if self._if_none_match(etag) or (not inm and variant["unmodified"] and self.headers.get("If-Modified-Since") == stamp):
            self.send_response(304)
            self.send_header("ETag", etag)
            self.send_header("Last-Modified", stamp)
            self.send_header("Vary", "Accept-Encoding")
            self.send_header("Cache-Control", "no-cache")
            self.end_headers()
            return None
        self.send_response(200)
        self.send_header("Content-Type", "text/html; charset=utf-8")
        if enc:
            self.send_header("Content-Encoding", enc)
        self.send_header("Vary", "Accept-Encoding")
        self.send_header("Cache-Control", "no-cache")
        self.send_header("Last-Modified", stamp)
        self.send_header("ETag", etag)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        if not head_only:
            self.wfile.write(body)

    def send_shard_meta(self, head_only=False):
        local = self.translate_path("/shard_meta.json")
        if not os.path.isfile(local):
            return False
        accepted = self._accepted_encodings()
        has_native_shard = _encoded_sibling(os.path.join(WEB, "assets.bin"), accepted, shard=True)
        if not has_native_shard:
            return False
        try:
            st = os.stat(local)
            with open(local, "r", encoding="utf-8") as f:
                meta = json.load(f)
            meta["brShards"] = True
            body = (json.dumps(meta, separators=(",", ":")) + "\n").encode("utf-8")
        except Exception:
            return False
        etag = '"%x-%x-br"' % (st.st_mtime_ns, len(body))
        stamp = email.utils.formatdate(st.st_mtime, usegmt=True)
        inm = self.headers.get("If-None-Match")
        if self._if_none_match(etag) or (not inm and self.headers.get("If-Modified-Since") == stamp):
            self.send_response(304)
            self.send_header("ETag", etag)
            self.send_header("Last-Modified", stamp)
            self.send_header("Cache-Control", "no-cache")
            self.send_header("Vary", "Accept-Encoding")
            self.end_headers()
            return True
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Cache-Control", "no-cache")
        self.send_header("Vary", "Accept-Encoding")
        self.send_header("Last-Modified", stamp)
        self.send_header("ETag", etag)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        if not head_only:
            self.wfile.write(body)
        return True

    def send_encoded(self, path, head_only=False):
        local = self.translate_path(path)
        shard = path in ("/assets.bin", "/assets_index.json", "/structures.bin", "/structures_index.json")
        if not shard and not COMPRESSIBLE.search(local):
            return False
        chosen = _encoded_sibling(local, self._accepted_encodings(), shard=shard)
        if not chosen:
            return False
        packed, encoding, st, local_mtime = chosen
        etag = self._etag(st, encoding)
        stamp = email.utils.formatdate(local_mtime, usegmt=True)
        inm = self.headers.get("If-None-Match")
        if self._if_none_match(etag) or (not inm and self.headers.get("If-Modified-Since") == stamp):
            self.send_response(304)
            self.send_header("ETag", etag)
            self.send_header("Last-Modified", stamp)
            self.send_header("Vary", "Accept-Encoding")
            self.end_headers()
            return True
        self.send_response(200)
        self.send_header("Content-Type", self.guess_type(local))
        self.send_header("Content-Encoding", encoding)
        self.send_header("Vary", "Accept-Encoding")
        self.send_header("Content-Length", str(st.st_size))
        self.send_header("Last-Modified", stamp)
        self.send_header("ETag", etag)
        self.end_headers()
        if not head_only:
            self._stream_file(packed)
        return True

    def log_message(self, fmt, *args):
        if not self.quiet:
            super().log_message(fmt, *args)

class QuietThreadingHTTPServer(http.server.ThreadingHTTPServer):
    daemon_threads = True
    allow_reuse_address = True

    def handle_error(self, request, client_address):
        _, exc, _ = sys.exc_info()
        if isinstance(exc, (ConnectionResetError, BrokenPipeError, ConnectionAbortedError)):
            return
        super().handle_error(request, client_address)

Server = QuietThreadingHTTPServer

def main():
    global WEB
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--web", default=WEB)
    parser.add_argument("--port", type=int, default=8262)
    parser.add_argument("--bind", default="127.0.0.1")
    parser.add_argument("--origin", help="public origin for preview tags, e.g. https://minecraft-web.example")
    parser.add_argument("--precompress", action="store_true", help="write .gz/.br files, then exit")
    parser.add_argument("--brotli-quality", type=int, default=11, choices=range(12), metavar="0-11",
                        help="with --precompress: Brotli quality (default 11; lgwin=24)")
    parser.add_argument("--quiet", action="store_true")
    parser.add_argument("--experiment", action="append", default=[], metavar="TAG[,TAG...]",
                        help="opt-in experiment tags to stamp into served index.html (use --list-experiments)")
    parser.add_argument("--list-experiments", action="store_true",
                        help="print available --experiment tags and exit")
    parser.add_argument("--coop-coep", nargs="?", const="credentialless", default=None,
                        choices=("credentialless", "require-corp"),
                        help="send COOP (same-origin) + COEP (default: credentialless, or require-corp) to unlock SharedArrayBuffer")
    args = parser.parse_args()
    if args.list_experiments:
        print(format_experiments_help())
        return 0
    WEB = os.path.abspath(args.web)
    Handler.quiet = args.quiet
    if args.precompress:
        precompress(WEB, args.brotli_quality, cache_dir=STAGE_CACHE)
        return 0
    try:
        cli_exps = parse_experiments(args.experiment)
    except ValueError as err:
        parser.error(str(err))
    staged_exps = ()
    shard_meta_path = os.path.join(WEB, "shard_meta.json")
    if os.path.isfile(shard_meta_path):
        try:
            with open(shard_meta_path, "r", encoding="utf-8") as smf:
                sm_obj = json.load(smf)
            if isinstance(sm_obj.get("experiments"), list):
                staged_exps = parse_experiments([str(x) for x in sm_obj["experiments"] if x])
        except Exception:
            staged_exps = ()
    audio_tags = {"super-compressed-audio", "ultra-audio", "aac-audio"}
    cli_has_audio = bool(set(cli_exps) & audio_tags)
    merged_in = [t for t in staged_exps if not (cli_has_audio and t in audio_tags)] + list(cli_exps)
    Handler.experiments = parse_experiments(merged_in) if merged_in else ()
    staged_audio_spec = _exp_audio_spec(staged_exps)
    Handler.staged_audio_tag = staged_audio_spec["tag"] if staged_audio_spec else None
    Handler.origin = args.origin.rstrip("/") if args.origin else None
    Handler.coop_coep = args.coop_coep
    Handler.audio_spec = _exp_audio_spec(Handler.experiments)
    if Handler.audio_spec:
        Handler.sfx_shas = _load_sfx_shas(WEB)
        Handler.ffmpeg_path = _find_ffmpeg()
    exp_note = ("  [EXPERIMENTS: %s]" % ", ".join(Handler.experiments)) if Handler.experiments else ""
    if Handler.audio_spec:
        exp_note += "  [LIVE-AUDIO: %s, %d SFX]" % (Handler.audio_spec["profile"], len(Handler.sfx_shas))
    if Handler.coop_coep:
        exp_note += "  [COOP+COEP: %s]" % Handler.coop_coep
    print("Minecraft Web on http://%s:%d/  (share links: /play/<server>)%s" % (args.bind, args.port, exp_note))
    QuietThreadingHTTPServer((args.bind, args.port), Handler).serve_forever()
    return 0

if __name__ == "__main__":
    sys.exit(main())
