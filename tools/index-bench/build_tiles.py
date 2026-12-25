"""Build the optional desktop benchmark operator on Windows AVX2/FMA hosts."""
import os
import shutil
import subprocess
import sys

from prepare_tiles import ROOT, OUT


def main():
    if sys.platform != "win32":
        raise SystemExit("This build helper is for the Windows x64 benchmark.")
    zig = ROOT / "build/native-tools/ziglang/zig.exe"
    if not zig.exists():
        zig = shutil.which("zig")
    if not zig:
        raise SystemExit("Install Zig or run python -m pip install --target build/native-tools ziglang==0.13.0")
    subprocess.run([sys.executable, "tools/index-bench/prepare_tiles.py", "--headers"], cwd=ROOT, check=True)
    os.environ.setdefault("ZIG_LOCAL_CACHE_DIR", str(ROOT / "build/zig-local"))
    subprocess.run([
        str(zig), "c++", "-target", "x86_64-windows-gnu", "-O3", "-DNDEBUG", "-std=c++17",
        "-fno-fast-math", "-ffp-contract=off", "-mavx2", "-mfma", "-shared", "-Ibuild/ort-native",
        "app/src/main/cpp/shared_q4.cpp", "-o", str(OUT / "vault_tiles.dll"),
    ], cwd=ROOT, check=True)


if __name__ == "__main__":
    main()
