"""Offline tests for verify-genesis.sh: token refusal and output filtering. Stdlib unittest only.

A loopback http.server stands in for a node. Every refusal case must exit 1 before curl runs, so
the test never waits on a timeout: the unroutable TEST-NET address would otherwise cost the full
curl --max-time.

Run:  python3 -I -m unittest discover -s scripts/local-testnet/deploy -p 'test_*.py'
"""
from __future__ import annotations

import http.server
import os
import shutil
import stat
import subprocess
import tempfile
import threading
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
SCRIPT = HERE / "verify-genesis.sh"
TOKEN = "tok-0123456789abcdef"
REFUSAL = "le jeton n'est envoy"
HOSTILE_BODY = b'{"chainId":4,"network":"stag\x1b[2J\xc2\x9bing"}'
CLEAN_BODY = b'{"chainId":4,"network":"staging","hash":"ABCD"}'


class _NodeStub(http.server.BaseHTTPRequestHandler):
    """Serves /info (a hostile network name by default: ESC and the C1 bytes C2 9B) and records
    Authorization."""

    seen_auth: list[str] = []
    body: bytes = HOSTILE_BODY

    def do_GET(self) -> None:  # noqa: N802 - stdlib naming
        _NodeStub.seen_auth.append(self.headers.get("Authorization", ""))
        body = _NodeStub.body
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, *args: object) -> None:
        pass


class VerifyGenesisTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), _NodeStub)
        cls.port = cls.server.server_address[1]
        threading.Thread(target=cls.server.serve_forever, daemon=True).start()

    @classmethod
    def tearDownClass(cls) -> None:
        cls.server.shutdown()
        cls.server.server_close()

    def run_raw(self, *args: str, token: str | None = TOKEN,
                path_prefix: str | None = None) -> subprocess.CompletedProcess:
        env = {k: v for k, v in os.environ.items() if not k.startswith("RHIZOME_VERIFY_")}
        if token is not None:
            env["RHIZOME_VERIFY_TOKEN"] = token
        if path_prefix is not None:
            env["PATH"] = path_prefix + os.pathsep + env["PATH"]
        return subprocess.run(
            ["bash", str(SCRIPT), *args], capture_output=True, text=True, timeout=30, env=env,
        )

    def run_script(self, *args: str, token: str | None = TOKEN,
                   path_prefix: str | None = None) -> subprocess.CompletedProcess:
        return self.run_raw(*args, "--network", "staging", token=token, path_prefix=path_prefix)

    def serve(self, body: bytes) -> str:
        previous = _NodeStub.body
        _NodeStub.body = body
        self.addCleanup(setattr, _NodeStub, "body", previous)
        return f"http://127.0.0.1:{self.port}"

    def assertRefusedWithoutSending(self, url: str) -> None:
        proc = self.run_script(url)
        self.assertEqual(proc.returncode, 1, msg=proc.stderr)
        self.assertIn(REFUSAL, proc.stderr)
        self.assertNotIn(TOKEN, proc.stdout + proc.stderr)

    def test_token_is_refused_over_plain_http_to_a_public_host(self) -> None:
        self.assertRefusedWithoutSending("http://192.0.2.1:3000")

    def test_token_is_refused_over_plain_http_to_a_dns_name(self) -> None:
        self.assertRefusedWithoutSending("http://node.example.org")

    def test_userinfo_cannot_make_a_public_host_look_like_loopback(self) -> None:
        self.assertRefusedWithoutSending("http://127.0.0.1@192.0.2.1:3000")

    def test_a_loopback_looking_dns_name_is_not_loopback(self) -> None:
        self.assertRefusedWithoutSending("http://127.0.0.1.example.org:3000")

    def test_token_passes_the_gate_over_https_to_a_public_host(self) -> None:
        # .invalid never resolves, so curl fails at once: exit 2 proves the gate let it through.
        proc = self.run_script("https://node.invalid:3000")
        self.assertEqual(proc.returncode, 2, msg=proc.stderr)

    def test_token_passes_the_gate_over_plain_http_to_ipv6_loopback(self) -> None:
        # Port 9 on loopback refuses at once: exit 2 again, and no token-refusal message.
        proc = self.run_script("http://[::1]:9")
        self.assertEqual(proc.returncode, 2, msg=proc.stderr)
        self.assertNotIn(REFUSAL, proc.stderr)

    def test_token_is_sent_to_loopback_and_control_characters_are_filtered(self) -> None:
        url = f"http://127.0.0.1:{self.port}"
        proc = self.run_script(url)
        self.assertEqual(proc.returncode, 3, msg=proc.stdout)  # network mismatch, as expected
        self.assertEqual(_NodeStub.seen_auth[-1], f"Bearer {TOKEN}")
        # The script colours its own verdict with ESC; the node's ESC[2J must not survive.
        self.assertNotIn("\x1b[2J", proc.stdout + proc.stderr)

    def test_a_hostile_value_cannot_reach_the_terminal_as_esc_or_a_c1_control(self) -> None:
        proc = self.run_script(self.serve(HOSTILE_BODY), token=None)
        out = proc.stdout + proc.stderr
        self.assertEqual(proc.returncode, 3, msg=out)  # the forged name is a mismatch, never a match
        # Every non-whitelisted byte of the node's value is shown as "?" (ESC, "[", C2, 9B); the
        # only ESC left are the script's own colour codes, and no C1 control (U+0080..U+009F) at all.
        self.assertIn("stag??2J??ing", out)
        self.assertNotIn("\x1b[2J", out)
        self.assertEqual([c for c in out if "\x80" <= c <= "\x9f"], [])

    def test_the_token_is_in_the_argv_of_no_process_the_script_starts(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            log = Path(tmp) / "argv.log"
            shim = Path(tmp) / "curl"
            # Records every argv curl is started with, then runs the real curl unchanged.
            shim.write_text(
                f'#!/bin/sh\nprintf "%s\\n" "$*" >> "{log}"\nexec "{shutil.which("curl")}" "$@"\n')
            shim.chmod(shim.stat().st_mode | stat.S_IXUSR)
            proc = self.run_script(self.serve(CLEAN_BODY), path_prefix=tmp)
            self.assertEqual(proc.returncode, 0, msg=proc.stdout + proc.stderr)
            self.assertTrue(log.exists(), "the curl shim was never started")
            self.assertNotIn(TOKEN, log.read_text())
        # ... yet the node did receive it: the header travels another way.
        self.assertEqual(_NodeStub.seen_auth[-1], f"Bearer {TOKEN}")

    def test_an_explicitly_empty_expectation_is_an_error_naming_the_option(self) -> None:
        url = self.serve(CLEAN_BODY)
        valid = {"--chain-id": "4", "--network": "staging", "--genesis-hash": "ABCD"}
        for option in valid:
            with self.subTest(option=option):
                # The other two expectations are valid, so only the empty option can be the cause.
                args = [x for k, v in valid.items() for x in (k, "" if k == option else v)]
                proc = self.run_raw(url, *args, token=None)
                self.assertEqual(proc.returncode, 1, msg=proc.stdout + proc.stderr)
                self.assertIn(option, proc.stderr)
                self.assertNotIn("OK", proc.stdout)

    def test_an_expectation_that_is_not_passed_is_still_skipped(self) -> None:
        proc = self.run_raw(self.serve(CLEAN_BODY), "--network", "staging", token=None)
        self.assertEqual(proc.returncode, 0, msg=proc.stdout + proc.stderr)
        self.assertIn("1 OK, 0 FAIL", proc.stdout)
        self.assertNotIn("chainId", proc.stdout)


if __name__ == "__main__":
    unittest.main()
