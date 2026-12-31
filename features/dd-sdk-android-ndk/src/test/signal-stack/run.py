#!/usr/bin/env python3
"""Run the 16 KiB worker and concurrent crash regressions against a release AAR on an arm64 Android device.

From the SDK root, select the device with ANDROID_SERIAL and run:
    ./gradlew :features:dd-sdk-android-ndk:checkArm64SignalStack

For a previous build, set ANDROID_NDK_HOME and run this script with --aar.
The watermark belongs to the standalone worker, not the app's ART process.
"""
import argparse
import json
import os
from pathlib import Path
import subprocess
import tempfile
import uuid
import zipfile

MODULE = Path(__file__).resolve().parents[3]
LIB = "libdatadog-native-lib.so"
# The handler collects IDs for .so names only. Give the PIE a known ID and
# a matching suffix so all deep recursive frames refer to one test image.
WORKER = "worker.so"
BUILD_ID = "1234567890abcdef1234567890abcdef12345678"


def adb(*args):
    return subprocess.check_output([os.environ.get("ADB", "adb"), *args], text=True, timeout=30)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--aar", type=Path, default=MODULE / "build/outputs/aar/dd-sdk-android-ndk-release.aar")
    parser.add_argument("--ndk", type=Path, default=os.environ.get("ANDROID_NDK_HOME"))
    args = parser.parse_args()
    if not args.ndk:
        parser.error("set ANDROID_NDK_HOME or pass --ndk")
    (compiler,) = args.ndk.glob("toolchains/llvm/prebuilt/*/bin/aarch64-linux-android23-clang")
    remote = "/data/local/tmp/ndk-stack-" + uuid.uuid4().hex
    with tempfile.TemporaryDirectory() as tmp:
        with zipfile.ZipFile(args.aar) as aar:
            (Path(tmp) / LIB).write_bytes(aar.read("jni/arm64-v8a/" + LIB))
        subprocess.run([compiler, "-O2", "-funwind-tables", "-I", MODULE / "src/main/cpp",
                        Path(__file__).resolve().with_name("worker.c"), "-L.", "-ldatadog-native-lib",
                        f"-Wl,--build-id=0x{BUILD_ID}", "-o", WORKER], cwd=tmp, check=True)
        adb("shell", "mkdir", remote)
        try:
            adb("push", str(Path(tmp) / LIB), str(Path(tmp) / WORKER), remote + "/")
            run = f"cd {remote} && chmod 755 {WORKER} && LD_LIBRARY_PATH=. ./{WORKER}"
            print(adb("shell", run + " stalled"), end="")
            adb("shell", f"cd {remote} && mkdir concurrent && cd concurrent"
                         f" && LD_LIBRARY_PATH=.. ../{WORKER} concurrent")
            concurrent = json.loads(adb("shell", "cat", remote + "/concurrent/crash_log"))
            images = [image["uuid"] for image in concurrent["binary_images"] if image["name"] == WORKER]
            if (concurrent["signal_name"] != "SIGSEGV" or images != [BUILD_ID]
                    or concurrent["stacktrace"].count(WORKER) != 70):
                raise RuntimeError("concurrent crash lost frames or the worker Build ID")
            print("PASS: concurrent SIGSEGV, 70 frames, matching Build ID")
            print(adb("shell", run), end="")
            # An overflow can also end in SIGSEGV. Require a complete, fresh report.
            report = json.loads(adb("shell", "cat", remote + "/crash_log"))
            lines = report["stacktrace"].splitlines()
            if (report["signal_name"] != "SIGSEGV" or len(lines) != 70
                    or not lines[-1].startswith("69  pc ") or "worker" not in lines[-1]):
                raise RuntimeError(f"unexpected crash report: {report['signal_name']}, {len(lines)} frames")
            print("PASS: worker SIGSEGV, 70 reported frames")
        finally:
            adb("shell", "rm", "-rf", remote)


if __name__ == "__main__":
    main()
