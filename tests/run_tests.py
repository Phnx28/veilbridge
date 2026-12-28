#!/usr/bin/env python3
"""Run VeilBridge pure JVM unit tests on any JDK 8+ with no Android SDK or device needed."""
import hashlib
import os
import pathlib
import shutil
import subprocess
import sys
import tempfile
import urllib.request

ROOT = pathlib.Path(__file__).resolve().parents[1]
APP = ROOT / "app" / "java" / "io" / "github" / "phnx28" / "veilbridge"
JSON_URL = "https://repo.maven.apache.org/maven2/org/json/json/20240303/json-20240303.jar"
JSON_SHA256 = "3cf6cd6892e32e2b4c1c39e0f52f5248a2f5b37646fdfbb79a66b46b618414ed"


def main() -> int:
    javac = shutil.which("javac")
    java = shutil.which("java")
    if not javac or not java:
        raise SystemExit("JDK (javac and java) is required on PATH")

    with tempfile.TemporaryDirectory(prefix="veilbridge-tests-") as tmp:
        tmp = pathlib.Path(tmp)
        jar = tmp / "json-20240303.jar"
        with urllib.request.urlopen(JSON_URL, timeout=60) as r:
            data = r.read()
        if hashlib.sha256(data).hexdigest() != JSON_SHA256:
            raise SystemExit("org.json test jar SHA-256 mismatch")
        jar.write_bytes(data)

        stubs = sorted(str(p) for p in (ROOT / "tests" / "stubs").rglob("*.java"))
        app_sources = [
            APP / "Proto.java", APP / "Http.java", APP / "Socks5.java", APP / "Logx.java",
            APP / "Prefs.java", APP / "Modes.java", APP / "AetherProcess.java", APP / "ConnectionText.java",
            APP / "NaturalSpline.java", APP / "UdpRelay.java", APP / "GeoRules.java",
            APP / "EliteApi.java", APP / "PartnerApi.java", APP / "HssSession.java",
            APP / "BypassPackages.java", APP / "TunnelHealth.java", APP / "NetworkMonitor.java",
        ]
        tests = sorted(str(p) for p in (ROOT / "tests" / "java").rglob("*.java"))
        sources = stubs + [str(p) for p in app_sources] + tests
        out = tmp / "classes"
        out.mkdir()

        subprocess.run([javac, "--release", "8", "-encoding", "UTF-8", "-cp", str(jar), "-d", str(out)] + sources,
                       check=True, timeout=120)
        subprocess.run([java, "-cp", f"{out}{os.pathsep}{jar}", "io.github.phnx28.veilbridge.PureUnitTests"],
                       check=True, timeout=90)
    print("All VeilBridge pure JVM tests passed.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
