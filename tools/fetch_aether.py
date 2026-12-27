#!/usr/bin/env python3
"""Download verified upstream Aether v2.5.0 Android arm64 release into jniLibs and license assets."""
import hashlib
import io
import pathlib
import sys
import tarfile
import time
import urllib.request

VERSION = "v2.5.0"
BASE = f"https://github.com/CluvexStudio/Aether/releases/download/{VERSION}"
TARBALL = "aether-android-arm64.tar.gz"
SHA256_URL = f"{BASE}/{TARBALL}.sha256"
URL = f"{BASE}/{TARBALL}"
# Pinned upstream release checksum (also cross-checked with published .sha256 sidecar).
PINNED_SHA256 = "24e5ada7cab528da4c876c6686c3b67f3500a70e4a146139f18a620800c12c5f"
AETHER_BINARY_SHA256 = "116ba398d5fd83fd95732293a233ba5a5c25753620f1678ccbd096501cef72a1"

ROOT = pathlib.Path(__file__).resolve().parents[1]


def fetch(url: str) -> bytes:
    print(f"fetching {url}", file=sys.stderr)
    for attempt in range(3):
        try:
            with urllib.request.urlopen(url, timeout=120) as r:
                return r.read()
        except Exception:
            if attempt == 2:
                raise
            time.sleep(2)


def sha256(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def main() -> int:
    data = fetch(URL)
    digest = sha256(data)
    sidecar = fetch(SHA256_URL).decode("utf-8", "replace").strip().split()[0].lower()
    if digest != sidecar or digest != PINNED_SHA256:
        raise SystemExit(f"checksum mismatch: got {digest}, sidecar {sidecar}, pinned {PINNED_SHA256}")
    print(f"verified tarball sha256 {digest}")

    jni_dir = ROOT / "jniLibs" / "arm64-v8a"
    lic_dir = ROOT / "app" / "assets" / "licenses"
    jni_dir.mkdir(parents=True, exist_ok=True)
    lic_dir.mkdir(parents=True, exist_ok=True)

    with tarfile.open(fileobj=io.BytesIO(data), mode="r:gz") as tf:
        names = tf.getnames()
        for m in tf.getmembers():
            if m.isdir() or not m.isfile():
                continue
            if m.size <= 0 or m.size > 64 * 1024 * 1024:
                raise SystemExit(f"archive member exceeds size limit or is empty: {m.name}")
            clean = m.name.lstrip("./")
            # Archives list members either bare or under a top-level folder.
            rel = clean.split("/", 1)[1] if "/" in clean and clean.split("/", 1)[0] not in ("pt", "LICENSES") else clean
            if rel == "aether":
                out = jni_dir / "libaether.so"
                out.write_bytes(tf.extractfile(m).read())
                out.chmod(0o755)
            elif rel.startswith("LICENSES/") and not clean.startswith("pt/"):
                (lic_dir / pathlib.Path(rel).name).write_bytes(tf.extractfile(m).read())

    bin_data = (jni_dir / "libaether.so").read_bytes()
    bdigest = sha256(bin_data)
    if bdigest != AETHER_BINARY_SHA256:
        raise SystemExit(f"libaether.so hash mismatch: {bdigest}")
    print(f"wrote {jni_dir / 'libaether.so'} ({len(bin_data)} bytes, sha256 {bdigest})")
    return 0


if __name__ == "__main__":
    sys.exit(main())
