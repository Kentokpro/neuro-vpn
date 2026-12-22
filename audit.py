"""Run against the Git index before publishing, in addition to a manual diff."""
import re, subprocess, os
from pathlib import Path
paths=subprocess.check_output(["git","ls-files","-z"]).decode().split("\0")
for name in filter(None,paths):
    data=subprocess.check_output(["git","show",":"+name]).decode()
    checks=[r"-----BEG[I]N .{0,16}PRIVATE KEY",r"\b(?:ghp_|github_pat_|AKIA)[A-Za-z0-9_]{15,}",
            r"(?<![\w+])[\w+/]{43}=",r"(?i)(?:token|password|secret|apikey)\s*=\s*['\x22][^'\x22]{12,}"]
    if os.getenv("ICE_HOST"): checks.append(re.escape(os.environ["ICE_HOST"]))
    if any(re.search(p,data) for p in checks): raise SystemExit("Review "+name)
    if Path(name).suffix in {".apk",".jks",".p12",".log",".env",".conf",".key",".pem",".sqlite"}:
        raise SystemExit("Private file: "+name)
print("Source scan complete")
