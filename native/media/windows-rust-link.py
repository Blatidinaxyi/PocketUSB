"""Use the NDK's Unicode-aware LLD with Rust's bundled Windows GNU CRT."""

import os
from pathlib import Path
import re
import subprocess
import sys

args = sys.argv[1:]
shared = "-shared" in args
for arg in args:
    if arg.startswith("@"):
        response = Path(arg[1:]).read_bytes()
        encoding = "utf-16" if response.startswith((b"\xff\xfe", b"\xfe\xff")) else "utf-8-sig"
        shared |= re.search(r'(?:^|[\s"])-shared(?:[\s"]|$)', response.decode(encoding)) is not None

crt_dir = Path(os.environ["POCKETUSB_HOST_RUST_LIB"])
crt = crt_dir / ("dllcrt2.o" if shared else "crt2.o")
linker = os.environ["POCKETUSB_HOST_LLD"]
entry = ["-e", "DllMainCRTStartup"] if shared else []
sys.exit(subprocess.run([linker, "-L", str(crt_dir), str(crt), *entry, *args]).returncode)
