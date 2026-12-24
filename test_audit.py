"""Offline release checks. The integration suite uses a disposable Git repository."""
from pathlib import Path
import base64
import hashlib
import os
import sqlite3
import subprocess
import sys
import tempfile
import unittest

import audit


class Rules(unittest.TestCase):
    def assert_blocked(self, value, reason, refs=(), digests=()):
        with self.assertRaisesRegex(audit.Blocked, reason):
            audit.inspect(value, refs, digests)

    def test_reference(self):
        value = os.urandom(18).hex().encode()
        self.assert_blocked(b"note " + value, "reference", {value})

    def test_code_digest(self):
        value = b"a" * 43
        self.assert_blocked(value, "token", (), {hashlib.sha256(value).hexdigest()})

    def test_wireguard(self):
        self.assert_blocked(base64.b64encode(os.urandom(32)), "WireGuard")

    def test_literals(self):
        for v in (b'password = "' + b'q' * 13 + b'"', b'token=' + b'r' * 30):
            self.assert_blocked(v, "assignment")

    def test_dynamic_access(self):
        audit.inspect(b'val token=device().getString("token")', (), ())

    def test_address(self):
        self.assert_blocked(b"8." + b"8." * 2 + b"8", "IP address")
        self.assert_blocked(b"2606:" + b"4700:" * 2 + b":1111", "IP address")

    def test_credential(self):
        self.assert_blocked(b"ghp" + b"_" + b"A" * 36, "credential")

    def test_scanner_cannot_be_substituted(self):
        from unittest.mock import patch
        with patch.dict(os.environ, ICE_GITLEAKS=__file__):
            with self.assertRaisesRegex(audit.Blocked, "integrity"):
                audit.independent(b"clean")


class Publication(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        state = self.root / "state"
        state.mkdir()
        for name in ("server.key", "server.pub", "tls.key", "cert.pem", "host"):
            (state / name).write_bytes(os.urandom(24).hex().encode())
        self.secret = os.urandom(24).hex().encode()
        (self.root / "pass").write_bytes(self.secret)
        db = sqlite3.connect(state / "devices.sqlite")
        db.execute("CREATE TABLE devices(code TEXT, auth TEXT)")
        db.close()
        self.env = {k: v for k, v in os.environ.items() if not k.startswith("GIT_")}
        self.env.update(ICE_PRIVATE=str(self.root), HOME=temp.name, GIT_CONFIG_NOSYSTEM="1")
        self.git("init", "-q")
        self.git("config", "user.name", "Test")
        self.git("config", "user.email", "test@example.invalid")
        self.doc = self.root / "README.md"
        self.doc.write_text("clean\n")
        self.git("add", "README.md")
        self.git("commit", "-qm", "base")

    def git(self, *args):
        return subprocess.check_output(["git", *args], cwd=self.root, env=self.env).strip()

    def run_guard(self, *args, data=b"", expect=None):
        p = subprocess.run([sys.executable, "-I", str(Path(audit.__file__).resolve()), *args],
                           cwd=self.root, env=self.env, input=data, capture_output=True)
        self.assertNotIn(self.secret, p.stdout + p.stderr)
        if expect:
            self.assertNotEqual(p.returncode, 0)
            self.assertIn(expect, p.stderr)
        else:
            self.assertEqual(p.returncode, 0, p.stderr)

    def test_staged_not_worktree(self):
        self.doc.write_bytes(self.secret)
        self.git("add", "README.md")
        self.doc.write_text("clean")
        self.run_guard(expect=b"reference")

    def test_private_ports_in_text(self):
        ports = self.root / "protected-ports.env"
        ports.write_text("export ICE_WG_PORT=12345\nexport ICE_API_PORT=23456\n")
        for value in ("12345", "23456"):
            self.doc.write_text("example endpoint " + value)
            self.git("add", "README.md")
            self.run_guard(expect=b"reference")
        ports.write_text("bad configuration")
        self.run_guard(expect=b"invalid private port reference")

    def test_swapped_preview(self):
        image = self.root / "docs/themes/01.webp"
        image.parent.mkdir(parents=True)
        image.write_bytes(b"replacement")
        self.git("add", "docs/themes/01.webp")
        self.run_guard(expect=b"unreviewed artwork")

    def test_unknown_preview(self):
        image = self.root / "docs/themes/99.webp"
        image.parent.mkdir(parents=True)
        image.write_bytes(b"new")
        self.git("add", "docs/themes/99.webp")
        self.run_guard(expect=b"unapproved")

    def test_forced_file(self):
        (self.root / "private.log").write_text("data")
        self.git("add", "-f", "private.log")
        self.run_guard(expect=b"unapproved")

    def test_message(self):
        (self.root / "message").write_bytes(self.secret)
        self.run_guard("--api", "message", expect=b"reference")

    def test_deleted_secret_in_second_ref(self):
        base = self.git("rev-parse", "HEAD")
        self.doc.write_bytes(self.secret)
        self.git("commit", "-qam", "temporary change")
        self.doc.write_text("clean")
        self.git("commit", "-qam", "clean again")
        self.run_guard()
        def ref(tip):
            return b"HEAD " + tip + b" refs/heads/test " + b"0" * 40 + b"\n"
        self.run_guard("--pre-push", data=ref(base) + ref(self.git("rev-parse", "HEAD")),
                       expect=b"reference")

    def test_independent_scanner(self):
        # A synthetic provider format outside the project rules.
        value = b"gl" + b"pat-" + os.urandom(10).hex().encode()
        audit.inspect(value, (), ())
        self.doc.write_bytes(value)
        self.git("add", "README.md")
        self.run_guard(expect=b"Gitleaks match")

    def test_clean_publication(self):
        (self.root / "message").write_text("release")
        self.run_guard("--api", "message")

    def test_missing_tool(self):
        self.env["ICE_GITLEAKS"] = str(self.root / "missing")
        self.run_guard(expect=b"incomplete audit")


if __name__ == "__main__":
    unittest.main()
