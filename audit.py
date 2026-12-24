"""Fail closed on staged files, proposed API snapshots and outgoing Git history."""
import argparse
import base64
import hashlib
import ipaddress
import os
from pathlib import Path
import re
import sqlite3
import subprocess
import sys
import tempfile

# Only previously reviewed artwork is eligible for automatic publication.
ART = {
    "docs/ice.webp": "5e4096478d5991f11576b29722895444ae012dc4",
    "docs/settings.webp": "011a8bfcc8d9ad70fb6e9c3e2cbfa297daec2685",
    "docs/themes/01.webp": "9543cd6d822c6c7a627efbb9bfd0701ba29fd178",
    "docs/themes/02.webp": "fe874b563aa39ac71189b3a50109f651d363fd10",
    "docs/themes/03.webp": "b684aba10fa22b498e3a40dc86dc3184cf5e994b",
    "docs/themes/04.webp": "b4d12e1adce0c407c80acd9e105dec242d2ac16e",
    "docs/themes/05.webp": "7570509a37edc22931089496d4d2743f05cd6de0",
    "docs/themes/06.webp": "c5133b8ca35dc4b60d5cd75457be09110f6042d3",
    "docs/themes/07.webp": "703a9f486c48d78f9610d98eba896604ef729a98",
    "docs/themes/08.webp": "b5faf1f35545b3cab9cccf21667e55ea5cf4a322",
    "docs/themes/09.webp": "b27773177ea230c272c3993ba776e5d79a2cb276",
    "docs/themes/10.webp": "fd73fd4c94a551f15208e48332548d19f1615930",
    "docs/themes/11.webp": "2dc665fb5848b6f97ada78ab5f1667b787ed45cb",
    "docs/themes/12.webp": "491418c330819bb7a79f561ac01c696c3e7a69f3",
    "docs/themes/13.webp": "1c2b7b0f14183a64e6ef4ae7c3aef28dd2a352a4",
    "docs/themes/14.webp": "8172deb8a5f0f3767d47334aa1b869c9be22466a",
    "docs/themes/15.webp": "e53d5c4f5dcd7e64550acd520be0d240c7ed5ba5",
    "docs/themes/16.webp": "0a8f254b95d9ca80fecb8392abd237d407003e24",
    "docs/themes/17.webp": "f42ea6652775e3edcfa3a5bfd68c6dfc64157e57",
    "docs/themes/18.webp": "f7b56cdcc748a3a4ec52c8053504d08650057452",
    "docs/themes/19.webp": "deeed62d03d5754ea905404a813e87ef51d67bad",
    "docs/themes/20.webp": "d9b21910c17cf20f8701120f87c602ce2abfcddc",
    "app/src/main/res/drawable-nodpi/ice_strip.webp": "d880c9f4c607eff2524fb03502b94515bc3d5836",
    "app/src/main/res/drawable-nodpi/nature_strip.webp": "e37bca0ab3b637d63322997bacc15d99771d47a6",
}
FILES = set("""
.gitignore README.md AGENTS.md audit.py test_audit.py font.sh settings.gradle.kts
build.gradle.kts gradle.properties app/build.gradle.kts app/src/main/AndroidManifest.xml
server/Dockerfile server/compose.yaml server/start.sh server/control.py server/issue.py
server/test_api.py server/test_events.py
""".split())
SOURCE = re.compile(r"app/src/(?:main|test)/java/ice/vpn/[A-Za-z0-9_]+\.kt|app/src/main/res/(?:drawable|layout|xml|values)/[\w-]+\.xml")
KNOWN_PUBLIC = {"1.1.1.1", "1.0.0.1", "224.0.0.0"}
RULES = {
    "key or certificate": r"-----BEG[I]N (?:[A-Z0-9 ]+ )?(?:KEY|CERTIFICATE|PKCS7)-----|ssh-(?:rsa|ed25519) AAAA",
    "credential": r"\b(?:gh[pousr]_|github_pat_|AKIA|ASIA|AIza|xox[baprs]-|sk-(?:live-|proj-)?)[\w-]{15,}",
    "token": r"\beyJ[\w-]{8,}\.[\w-]{8,}\.[\w-]+|\b\d{7,12}:[\w-]{30,}",
    "authorization": r"(?i)\b(?:bearer|basic)\s+[\w+/=.-]{12,}|\w+://[^\s/:@]+:[^\s/@]+@",
    "secret assignment": r"""(?imx)\b(?:pass(?:word|wd)?|secret|token|auth|api[_-]?key|private[_-]?key|presharedkey|ice_host|ice_cert|activation[_-]?code|storepassword|keypassword)\b['"]?\s*[:=]\s*(?:['"][^'"\r\n$]{8,}['"]|[a-z0-9_+/!@.=-]{8,}(?=\s*(?:$|[;,#])))""",
    "embedded data": r"(?i)git-lfs\.github\.com/spec/v1|data:\w+/[^;\s]+;base64,",
    "local path": r"(?i)/(?:home|Users)/[\w.-]+/|[A-Z]:\\Users\\|/roo[t]/|\bvmi\d{5,}\b",
    "private download": r"/first/[A-Za-z0-9_-]{20,}",
}
RULES = {label: re.compile(pattern) for label, pattern in RULES.items()}
WG = re.compile(r"(?<![\w+/-])([A-Za-z0-9_+/-]{43})(=?)(?![\w+/-])")
IP = re.compile(r"(?<![\d.])(?:\d{1,3}\.){3}\d{1,3}(?![\d.])|(?<![\w:])(?:[a-fA-F0-9]{0,4}:){2,}[a-fA-F0-9:]{1,39}(?![\w:])")
# Verified upstream Gitleaks 8.30.1 Linux x86_64 executable.
SCANNER_SHA256 = "88f91962aa2f93ac6ab281d553b9e125f5197bbbce38f9f2437f7299c32e5509"


class Blocked(Exception):
    pass


def git(*args):
    return subprocess.check_output(["git", "--no-replace-objects", *args], stderr=subprocess.DEVNULL)


def references():
    """Load comparands locally. Never send these to the external scanner."""
    private = Path(os.environ["ICE_PRIVATE"])
    state = private / "state"
    values = set()
    for path in (state / "host", state / "server.key", state / "server.pub",
                 state / "tls.key", state / "cert.pem", private / "pass"):
        raw = path.read_bytes().strip()
        if len(raw) < 6:
            raise Blocked("missing private reference")
        values.add(raw)
        values.add(base64.b64encode(raw).rstrip(b"="))
        if raw.startswith(b"-----"):
            parts = [line for line in raw.splitlines() if not line.startswith(b"-")]
            values.update(line for line in parts if len(line) >= 24)
            values.add(b"".join(parts))
    db = (state / "devices.sqlite").resolve().as_uri() + "?mode=ro"
    conn = sqlite3.connect(db, uri=True, timeout=3)
    try:
        digests = {v for row in conn.execute("SELECT code,auth FROM devices") for v in row if v}
    finally:
        conn.close()
    values.update(v.encode() for v in digests)
    # Compare against private deployment settings even when a value occurs in
    # a message, script, comment or another allowed source file.
    ports = private / "protected-ports.env"
    if ports.exists():
        lines = ports.read_bytes().splitlines()
        for key in (b"ICE_WG_PORT", b"ICE_API_PORT"):
            prefix = b"export " + key + b"="
            matches = [line[len(prefix):] for line in lines if line.startswith(prefix)]
            if (len(matches) != 1 or not matches[0].isdigit()
                    or not 1024 <= int(matches[0]) <= 65535):
                raise Blocked("invalid private port reference")
            values.add(matches[0])
    return values, digests


def inspect(raw, values, digests):
    if any(v in raw for v in values):
        raise Blocked("private reference")
    text = raw.decode("utf-8")
    if "\x00" in text:
        raise Blocked("binary data")
    for label, pattern in RULES.items():
        if pattern.search(text):
            raise Blocked(label)
    for token, pad in WG.findall(text):
        if pad or hashlib.sha256(token.encode()).hexdigest() in digests or (
                re.search("[a-z]", token) and re.search("[A-Z]", token) and re.search("[0-9]", token)):
            raise Blocked("possible WireGuard key or activation token")
    for literal in IP.findall(text):
        try:
            ip = ipaddress.ip_address(literal)
        except ValueError:
            continue
        if ip.is_global and literal not in KNOWN_PUBLIC:
            raise Blocked("external IP address")


def independent(payload):
    tool = Path(os.environ["ICE_GITLEAKS"]).resolve()
    if hashlib.sha256(tool.read_bytes()).hexdigest() != SCANNER_SHA256:
        raise Blocked("scanner integrity")
    # Ignore repository-controlled allowlists and config. Do not retain output.
    with tempfile.TemporaryDirectory() as isolated:
        result = subprocess.run([str(tool), "stdin", "--no-banner", "--redact=100",
                                 "--ignore-gitleaks-allow", "--exit-code=42"],
                                input=payload, cwd=isolated, env={"HOME": isolated, "PATH": os.defpath},
                                stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=90)
    if result.returncode:
        raise Blocked("Gitleaks match" if result.returncode == 42 else "Gitleaks failure")


class Audit:
    def __init__(self):
        self.values, self.digests = references()
        self.seen = set()
        self.commits = set()
        self.payload = bytearray()

    def check(self, data, location):
        try:
            inspect(data, self.values, self.digests)
        except Blocked as error:
            raise Blocked(f"{location} / {error}") from None
        self.payload.extend(data + b"\n\n")

    def snapshot(self, tree):
        for entry in git("ls-tree", "-rz", tree).split(b"\0"):
            if not entry:
                continue
            info, path = entry.split(b"\t", 1)
            mode, kind, oid = info.decode().split()
            name = path.decode()
            if mode not in ("100644", "100755") or kind != "blob":
                raise Blocked("link or submodule")
            self.check(path, "path")
            if name in ART:
                if ART[name] != oid:
                    raise Blocked("unreviewed artwork")
                continue
            if name not in FILES and not SOURCE.fullmatch(name):
                raise Blocked("unapproved file type or path")
            if oid not in self.seen:
                self.seen.add(oid)
                if int(git("cat-file", "-s", oid)) > 1024 * 1024:
                    raise Blocked("oversized file")
                self.check(git("cat-file", "blob", oid), "blob " + oid[:10])

    def history(self, tip):
        if git("rev-parse", "--is-shallow-repository").strip() != b"false":
            raise Blocked("incomplete history")
        while git("cat-file", "-t", tip).strip() == b"tag":
            tag = git("cat-file", "tag", tip)
            self.check(tag, "tag")
            tip = tag.splitlines()[0].split()[1].decode()
        if git("cat-file", "-t", tip).strip() != b"commit":
            raise Blocked("non-commit ref")
        for commit in git("rev-list", tip).decode().splitlines():
            if commit not in self.commits:
                self.commits.add(commit)
                self.check(git("cat-file", "commit", commit), "commit " + commit[:10])
                self.snapshot(commit)


def main():
    parser = argparse.ArgumentParser()
    group = parser.add_mutually_exclusive_group()
    group.add_argument("--pre-push", action="store_true")
    group.add_argument("--message", type=Path)
    group.add_argument("--api", type=Path, help="file containing the exact proposed commit message")
    group.add_argument("--history", help="commit or tag to review")
    args = parser.parse_args()
    audit = Audit()
    tree = None
    if args.pre_push:
        for line in sys.stdin.buffer:
            local, oid, remote, old = line.split()
            if not re.fullmatch(b"[a-f0-9]{40}", oid):
                raise Blocked("invalid push input")
            if oid != b"0" * 40:
                audit.check(remote, "ref")
                audit.history(oid.decode())
    elif args.history:
        audit.history(git("rev-parse", "--verify", "--end-of-options", args.history).strip().decode())
    else:
        tree = git("write-tree").decode().strip()
        audit.snapshot(tree)
        if args.api:
            audit.history("HEAD")
        if args.message or args.api:
            audit.check((args.message or args.api).read_bytes(), "message")
    if audit.payload:
        independent(bytes(audit.payload))
    print(f"PASS project + Gitleaks | {len(audit.seen)} text blobs | {len(audit.commits)} commits")
    if tree:
        print("Checked tree", tree)


if __name__ == "__main__":
    try:
        main()
    except Blocked as error:
        sys.exit(f"BLOCKED: {error}")
    except Exception as error:
        sys.exit(f"BLOCKED: incomplete audit ({type(error).__name__})")
