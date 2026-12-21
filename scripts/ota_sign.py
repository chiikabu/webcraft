#!/usr/bin/env python3
"""Offline release signing. Keep the JSON key ({"seed": "<base64>"}) outside the repo.

RFC 8032 Ed25519 with extended Edwards coordinates. Python big integers are
variable-time, so sign only on a trusted build host, never as a network service.
"""

import argparse
import base64
import hashlib
import json
import os
from pathlib import Path
import secrets

if __package__:
    from .buildlib.io_utils import write_bytes_atomic
else:
    from buildlib.io_utils import write_bytes_atomic


DEFAULT_OTA_PUBKEY_B64 = "3ENXrvlpV0cEyBJf0/c+eRFBAGuly5ywBY1jUQBlRlc="
DOMAIN = b"webcraft-ota-v1\n"
FIELDS = ("schemaVersion", "version", "minecraftVersion", "releaseDate")

P = 2**255 - 19
L = 2**252 + 27742317777372353535851937790883648493
D = -121665 * pow(121666, -1, P) % P
I = pow(2, (P - 1) // 4, P)
IDENTITY = (0, 1, 1, 0)


def _add(p, q):
    x, y, z, t = p
    u, v, w, s = q
    a = (y - x) * (v - u) % P
    b = (y + x) * (v + u) % P
    c = 2 * D * t * s % P
    d = 2 * z * w % P
    e, f, g, h = b - a, d - c, d + c, b + a
    return e * f % P, g * h % P, f * g % P, e * h % P


def _mul(point, n):
    result = IDENTITY
    while n:
        if n & 1:
            result = _add(result, point)
        point = _add(point, point)
        n >>= 1
    return result


def _le(raw):
    return int.from_bytes(raw, "little")


def _encode(point):
    x, y, z, _ = point
    inv = pow(z, -1, P)
    return (y * inv % P | ((x * inv % P & 1) << 255)).to_bytes(32, "little")


def _decode(raw):
    n = _le(raw)
    sign, y = n >> 255, n & (2**255 - 1)
    if y >= P:
        raise ValueError("non-canonical y")
    xx = (y*y - 1) * pow(D*y*y + 1, -1, P) % P
    x = pow(xx, (P + 3) // 8, P)
    if x*x % P != xx:
        x = x * I % P
    if x*x % P != xx or (x == 0 and sign):
        raise ValueError("invalid Edwards point")
    if x & 1 != sign:
        x = P - x
    return x, y, 1, x * y % P


BASE = _decode(b"\x58" + b"\x66" * 31)


def _expand(seed):
    if len(seed) != 32:
        raise ValueError("Ed25519 requires a 32-byte seed")
    h = hashlib.sha512(seed).digest()
    return (_le(h[:32]) & (2**254 - 8)) | 2**254, h[32:]


def public_key(seed):
    return _encode(_mul(BASE, _expand(seed)[0]))


def generate_keypair():
    """Return (32-byte signing seed, 32-byte public key)."""
    seed = secrets.token_bytes(32)
    return seed, public_key(seed)


def sign(message, seed):
    scalar, prefix = _expand(seed)
    key = _encode(_mul(BASE, scalar))
    r = _le(hashlib.sha512(prefix + message).digest()) % L
    encoded_r = _encode(_mul(BASE, r))
    k = _le(hashlib.sha512(encoded_r + key + message).digest()) % L
    return encoded_r + ((r + k * scalar) % L).to_bytes(32, "little")


def verify(message, signature, key):
    if len(signature) != 64 or len(key) != 32 or _le(signature[32:]) >= L:
        return False
    try:
        a = _decode(key)
        r = _decode(signature[:32])
    except ValueError:
        return False
    if _encode(_mul(a, 8)) == _encode(IDENTITY):
        return False
    k = _le(hashlib.sha512(signature[:32] + key + message).digest()) % L
    return _encode(_mul(BASE, _le(signature[32:]))) == _encode(_add(r, _mul(a, k)))


def _b64(data):
    return base64.b64encode(data).decode("ascii")


def load_signing_key(path_or_env=None):
    """Read JSON from the supplied path, or WEBCRAFT_OTA_KEY (path or JSON)."""
    source = path_or_env or os.environ.get("WEBCRAFT_OTA_KEY")
    if not source:
        raise ValueError("--ota-out requires --ota-key or WEBCRAFT_OTA_KEY")
    raw = str(source) if str(source).lstrip().startswith("{") else Path(source).read_text(encoding="utf-8")
    data = json.loads(raw)
    if not isinstance(data, dict):
        raise ValueError("expected an OTA signing key JSON object")
    encoded = data.get("seed") or data.get("seedB64") or data.get("seed_b64")
    if not isinstance(encoded, str) or len(seed := base64.b64decode(encoded, validate=True)) != 32:
        raise ValueError("OTA key must contain a base64 32-byte Ed25519 seed")
    return seed


def sign_manifest(payload_obj, seed_bytes):
    payload = json.dumps(payload_obj, separators=(",", ":"), sort_keys=True)
    signature = sign(DOMAIN + payload.encode("utf-8"), seed_bytes)
    return {**{k: payload_obj[k] for k in FIELDS}, "payload": payload, "signature": _b64(signature)}


def verify_manifest(manifest_dict, pubkey_b64=DEFAULT_OTA_PUBKEY_B64):
    """Verify the exact payload string and its duplicated envelope fields."""
    try:
        payload = manifest_dict["payload"]
        signature = base64.b64decode(manifest_dict["signature"], validate=True)
        key = base64.b64decode(pubkey_b64, validate=True)
        if not isinstance(payload, str) or not verify(DOMAIN + payload.encode("utf-8"), signature, key):
            return False
        parsed = json.loads(payload)
        return parsed["schemaVersion"] == 1 and all(parsed[k] == manifest_dict[k] for k in FIELDS)
    except (KeyError, TypeError, ValueError):
        return False


def write_ota_release(out_dir, version_info, variants_data, key_path):
    """Publish chunks first, then replace the signed manifest in one rename.

    Each variant supplies a cacheKey and a chunks mapping from payload ID to
    its bytes before HTML transport encoding.
    """
    seed = load_signing_key(key_path)
    root = Path(out_dir)
    payload = {k: version_info[k] for k in FIELDS}
    payload["variants"] = {}
    written = set()
    for name, variant in variants_data.items():
        chunks = {}
        for part, raw in variant["chunks"].items():
            digest = hashlib.sha256(raw).hexdigest()
            path = f"chunks/{digest}.bin"
            if digest not in written:
                write_bytes_atomic(root / path, raw)
                written.add(digest)
            chunks[part] = {"sha256": digest, "size": len(raw), "path": path,
                            "enc": "raw-deflate" if part == "p-boot" else "bin"}
        payload["variants"][name] = {"cacheKey": variant["cacheKey"], "chunks": chunks}
    manifest = sign_manifest(payload, seed)
    if not verify_manifest(manifest, _b64(public_key(seed))):
        raise ValueError("OTA manifest failed signature verification")
    write_bytes_atomic(root / "manifest.json", (json.dumps(manifest, indent=2) + "\n").encode("utf-8"))
    return manifest


# RFC 8032 section 7.1, tests 1 through 3: seed, public key, message, signature.
VECTORS = (
    ("9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60",
     "d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a", "",
     "e5564300c360ac729086e2cc806e828a84877f1eb8e5d974d873e06522490155"
     "5fb8821590a33bacc61e39701cf9b46bd25bf5f0595bbe24655141438e7a100b"),
    ("4ccd089b28ff96da9db6c346ec114e0f5b8a319f35aba624da8cf6ed4fb8a6fb",
     "3d4017c3e843895a92b70aa74d1b7ebc9c982ccf2ec4968cc0cd55f12af4660c", "72",
     "92a009a9f0d4cab8720e820b5f642540a2b27b5416503f8fb3762223ebdb69da"
     "085ac1e43e15996e458f3613d0f11d8c387b2eaeb4302aeeb00d291612bb0c00"),
    ("c5aa8df43f9f837bedb7442f31dcb7b166d38535076f094b85ce3a2e0b4458f7",
     "fc51cd8e6218a1a38da47ed00230f0580816ed13ba3303ac5deb911548908025", "af82",
     "6291d657deec24024827e69c3abe01a30ce548a284743a445e3680d7db5ac3ac"
     "18ff9b538d16f290ae67f760984dc6594a7c15e9716ed28dc027beceea1ec40a"),
)


def selfcheck():
    for i, vector in enumerate(VECTORS, 1):
        seed, key, msg, sig = map(bytes.fromhex, vector)
        if public_key(seed) != key or sign(msg, seed) != sig or not verify(msg, sig, key):
            raise AssertionError(f"RFC 8032 vector {i} failed")
    seed, key = generate_keypair()
    manifest = sign_manifest(dict(schemaVersion=1, version="26.3.1", minecraftVersion="26.3",
                                  releaseDate="2026-01-01", variants={}), seed)
    if not verify_manifest(manifest, _b64(key)):
        raise AssertionError("manifest round trip failed")
    manifest["payload"] += " "
    if verify_manifest(manifest, _b64(key)):
        raise AssertionError("accepted modified payload")
    print("PASS: RFC 8032 vectors 1-3, manifest round trip and tamper rejection")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--selfcheck", action="store_true", required=True)
    parser.parse_args()
    selfcheck()
