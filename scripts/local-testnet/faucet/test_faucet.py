"""Offline unit tests for faucet.py and its systemd unit. Stdlib unittest only; no node, no
network, no real key. The wallet CLI is replaced by a tiny script written into a temporary
directory, so every subprocess the faucet starts is one this file controls.

Run:  python3 -I -m unittest discover -s scripts/local-testnet/faucet -p 'test_*.py'
"""
from __future__ import annotations

import http.client
import http.server
import io
import json
import os
import socket
import sys
import tempfile
import threading
import time
import unittest
from datetime import datetime, timezone
from pathlib import Path
from unittest import mock

import faucet

HERE = Path(__file__).resolve().parent
NODE_UNIT = HERE.parent / "deploy" / "rhizome-node.service"
FAUCET_UNIT = HERE.parent / "deploy" / "rhizome-faucet.service"

# Stands in for `app-wallet`. It keeps the node's view in mock-node.json: "confirmed" is the
# nonce the node reports as nextNonce (it only moves when a test "mines"), "fail_send" makes
# `send` exit non-zero (with "fail_message" on stderr), "fail_balance" makes `balance` exit
# non-zero, "fail_address" is a count of `address` calls to refuse, and "send_status" is the status
# `send` prints while exiting 0 (SUCCESS unless a test changes it). Every `send` argv is appended to
# sends.jsonl so tests can inspect it.
MOCK_WALLET = """\
import json, os, sys
here = os.path.dirname(os.path.abspath(sys.argv[0]))
state_path = os.path.join(here, "mock-node.json")
with open(state_path) as f:
    s = json.load(f)
args = sys.argv[1:]
if args[0] == "address":
    if s.get("fail_address", 0) > 0:
        s["fail_address"] -= 1
        with open(state_path, "w") as f:
            json.dump(s, f)
        print("address refused by mock node", file=sys.stderr)
        sys.exit(1)
    print(s["address"])
elif args[0] == "balance":
    if s.get("fail_balance"):
        print("balance refused by mock node", file=sys.stderr)
        sys.exit(1)
    print("balance: 0 RHZ (0 base units)")
    print("nextNonce: " + str(s["confirmed"]))
elif args[0] == "send":
    with open(os.path.join(here, "sends.jsonl"), "a") as f:
        f.write(json.dumps(args) + "\\n")
    if s.get("fail_send"):
        print(s.get("fail_message", "send refused by mock node"), file=sys.stderr)
        sys.exit(1)
    print("txid: 00")
    print("status: " + s.get("send_status", "SUCCESS"))
else:
    sys.exit(2)
"""


def make_address(seed: int) -> str:
    # The checksum comes from the code under test; AddressChecksumVectorTests is the independent pin.
    body = bytes([1]) + seed.to_bytes(20, "big")
    return (body + faucet.address_checksum(body)).hex().upper()


class MockWallet:
    def __init__(self, tmp: Path):
        self.dir = tmp
        self.path = tmp / "wallet"
        self.path.write_text(f"#!{sys.executable}\n" + MOCK_WALLET)
        self.path.chmod(0o755)
        self.node_state = tmp / "mock-node.json"
        self.sends = tmp / "sends.jsonl"
        self.set(confirmed=0, fail_send=False, fail_balance=False, fail_address=0)

    def set(self, **kw) -> None:
        data = json.loads(self.node_state.read_text()) if self.node_state.exists() else {
            "address": make_address(99)}
        data.update(kw)
        self.node_state.write_text(json.dumps(data))

    def send_argvs(self) -> list[list[str]]:
        if not self.sends.exists():
            return []
        return [json.loads(line) for line in self.sends.read_text().splitlines()]


class FakeNodeFaucet(faucet.Faucet):
    """The real Faucet, with the /stats reachability probe answered locally and pending drips
    aged on a fake monotonic clock (tests drive it with the same FakeClock unless they say
    otherwise)."""

    def __init__(self, config, clock=time.time, monotonic=None):
        super().__init__(config, clock=clock)
        self.monotonic = clock if monotonic is None else monotonic

    def _node_reachable(self) -> bool:
        return True


class FakeClock:
    def __init__(self, now: float = 1_000_000.0):
        self.now = now

    def __call__(self) -> float:
        return self.now

    def advance(self, seconds: float) -> None:
        self.now += seconds


def make_config(tmp: Path, wallet: MockWallet, **overrides) -> faucet.Config:
    values = dict(
        node_url="http://127.0.0.1:9", key_file=tmp / "faucet.key", passphrase_file=None,
        wallet_bin=wallet.path, state_file=tmp / "state.json", drip_rhz="1",
        drip_base_units=10000, fee_rhz="0", cooldown_seconds=600, ip_daily_cap=5,
        daily_budget_base_units=10**9, pow_difficulty_bits=0, pow_ttl_seconds=120,
        wallet_timeout_seconds=10.0, node_probe_timeout_seconds=1.0, host="127.0.0.1",
        port=0, trust_xff=False)
    values.update(overrides)
    return faucet.Config(**values)


class FaucetTestCase(unittest.TestCase):
    def setUp(self):
        tmpdir = tempfile.TemporaryDirectory()
        self.addCleanup(tmpdir.cleanup)
        self.tmp = Path(tmpdir.name)
        (self.tmp / "faucet.key").write_text("unused by the mock\n")
        self.wallet = MockWallet(self.tmp)

    def new_faucet(self, clock=time.time, monotonic=None, **overrides) -> FakeNodeFaucet:
        return FakeNodeFaucet(make_config(self.tmp, self.wallet, **overrides), clock=clock,
                              monotonic=monotonic)

    def state_json(self) -> dict:
        return json.loads((self.tmp / "state.json").read_text())

    def serve(self, faucet_obj, socket_timeout: float = faucet.CLIENT_SOCKET_TIMEOUT_SECONDS) -> int:
        server = http.server.ThreadingHTTPServer(
            ("127.0.0.1", 0), faucet.make_handler(faucet_obj, socket_timeout=socket_timeout))
        threading.Thread(target=server.serve_forever, daemon=True).start()
        self.addCleanup(server.server_close)
        self.addCleanup(server.shutdown)
        return server.server_address[1]


class ClientIpTests(unittest.TestCase):
    def test_ipv6_clients_in_one_slash64_share_a_cap_key(self):
        a = faucet.client_ip("2001:db8:0:1:aaaa::1", [], False)
        b = faucet.client_ip("2001:db8:0:1:ffff:ffff:0:9", [], False)
        self.assertEqual(a, b, "a /64 is one customer's allocation: rotating inside it must not "
                               "reset the per-IP cap")

    def test_ipv6_clients_in_different_slash64s_get_different_keys(self):
        a = faucet.client_ip("2001:db8:0:1::1", [], False)
        b = faucet.client_ip("2001:db8:0:2::1", [], False)
        self.assertNotEqual(a, b)

    def test_ipv4_keeps_the_full_address(self):
        self.assertEqual(faucet.client_ip("192.0.2.7", [], False), "192.0.2.7")
        self.assertNotEqual(faucet.client_ip("192.0.2.7", [], False),
                            faucet.client_ip("192.0.2.8", [], False))

    def test_trust_xff_keys_on_the_rightmost_literal_hop(self):
        self.assertEqual(faucet.client_ip("127.0.0.1", ["9.9.9.9, 203.0.113.5"], True),
                         "203.0.113.5")

    def test_trust_xff_accepts_a_bracketed_ipv6_literal_and_keys_it_on_its_64(self):
        # The node's XFF parser accepts a bracketed IPv6 literal; the faucet must agree.
        self.assertEqual(faucet.client_ip("127.0.0.1", ["[2001:db8:0:1::5]"], True),
                         faucet.client_ip("127.0.0.1", ["2001:db8:0:1::6"], True))

    def test_an_ipv4_mapped_ipv6_hop_is_keyed_as_its_ipv4_address(self):
        # Otherwise every ::ffff:a.b.c.d would share the one /64 of the all-zero prefix.
        self.assertEqual(faucet.client_ip("127.0.0.1", ["::ffff:192.0.2.7"], True), "192.0.2.7")
        self.assertNotEqual(faucet.client_ip("127.0.0.1", ["::ffff:192.0.2.7"], True),
                            faucet.client_ip("127.0.0.1", ["::ffff:198.51.100.7"], True))

    def test_trust_xff_hostname_hop_falls_back_to_the_socket_peer(self):
        self.assertEqual(faucet.client_ip("127.0.0.1", ["203.0.113.5, proxy.example"], True),
                         "127.0.0.1")

    def test_trust_xff_refuses_an_ipv6_zone_id_as_a_literal(self):
        # The node's parser rejects a scope id; ipaddress accepts it, so the faucet must not.
        self.assertEqual(faucet.client_ip("127.0.0.1", ["2001:db8:0:1::5%eth0"], True), "127.0.0.1")

    def test_trust_xff_reads_a_leading_zero_ipv4_hop_as_decimal_like_the_node(self):
        # The node's parseIpv4Literal takes 010 as decimal 10; ipaddress refuses it outright.
        self.assertEqual(faucet.client_ip("127.0.0.1", ["010.0.0.1"], True), "10.0.0.1")

    def test_trust_xff_refuses_a_bracketed_ipv4_hop(self):
        # Brackets are an IPv6-only form; the node falls back to the socket peer for "[a.b.c.d]".
        self.assertEqual(faucet.client_ip("127.0.0.1", ["[192.0.2.7]"], True), "127.0.0.1")

    def test_trust_xff_refuses_an_ipv4_octet_overflow(self):
        self.assertEqual(faucet.client_ip("127.0.0.1", ["300.1.1.1"], True), "127.0.0.1")


class EnvironmentFlagTests(unittest.TestCase):
    def parse(self, env: dict, argv_extra: list[str] | None = None):
        with mock.patch.dict(os.environ):
            for key in ("RHIZOME_FAUCET_TRUST_XFF", "RHIZOME_FAUCET_NETWORK"):
                os.environ.pop(key, None)
            os.environ.update(env)
            return faucet.parse_args(["--key-file", str(self.keyfile)] + (argv_extra or []))

    def setUp(self):
        tmpdir = tempfile.TemporaryDirectory()
        self.addCleanup(tmpdir.cleanup)
        self.keyfile = Path(tmpdir.name) / "k"
        self.keyfile.write_text("x")

    def test_trust_xff_defaults_to_off(self):
        self.assertFalse(self.parse({}).trust_xff)

    def test_trust_xff_env_true_is_the_env_equivalent_of_the_flag(self):
        self.assertTrue(self.parse({"RHIZOME_FAUCET_TRUST_XFF": "true"}).trust_xff)
        self.assertTrue(self.parse({"RHIZOME_FAUCET_TRUST_XFF": "TRUE"}).trust_xff)

    def test_trust_xff_env_false_is_off(self):
        self.assertFalse(self.parse({"RHIZOME_FAUCET_TRUST_XFF": "false"}).trust_xff)

    def test_trust_xff_env_refuses_anything_but_true_or_false(self):
        # The node's RHIZOME_TRUST_XFF refuses "yes" and "1" rather than reading them as false.
        with self.assertRaises(SystemExit):
            self.parse({"RHIZOME_FAUCET_TRUST_XFF": "yes"})

    def test_network_is_read_from_env_and_checked_against_known_networks(self):
        self.assertEqual(self.parse({"RHIZOME_FAUCET_NETWORK": "devnet"}).network, "devnet")
        with self.assertRaises(SystemExit):
            self.parse({"RHIZOME_FAUCET_NETWORK": "bogus"})

    def test_network_flag_wins_over_env(self):
        args = self.parse({"RHIZOME_FAUCET_NETWORK": "devnet"}, ["--network", "staging"])
        self.assertEqual(args.network, "staging")

    def test_a_blank_network_env_means_unset(self):
        # Blank reads as unset, as RHIZOME_FAUCET_TRUST_XFF's blank does, not as a refused name.
        self.assertIsNone(self.parse({"RHIZOME_FAUCET_NETWORK": ""}).network)


class StartupWarningTests(unittest.TestCase):
    def setUp(self):
        tmpdir = tempfile.TemporaryDirectory()
        self.addCleanup(tmpdir.cleanup)
        self.tmp = Path(tmpdir.name)
        self.keyfile = self.tmp / "k"
        self.keyfile.write_text("x")
        self.keyfile.chmod(0o600)
        self.wallet = self.tmp / "wallet"
        self.wallet.write_text("#!/bin/sh\n")
        self.wallet.chmod(0o755)

    def startup_stderr(self, *extra: str) -> str:
        args = faucet.parse_args(["--key-file", str(self.keyfile), "--wallet-bin", str(self.wallet),
                                  "--state-file", str(self.tmp / "state.json"), *extra])
        with mock.patch("sys.stderr") as err, mock.patch.dict(os.environ):
            os.environ.pop("RHIZOME_FAUCET_NETWORK", None)
            faucet.build_config(args)
        return "".join(c.args[0] for c in err.write.call_args_list)

    def test_startup_warns_that_the_network_is_unset(self):
        # Without --network the wallet refuses an unpinned key's first send: say so at startup.
        self.assertIn("--network", self.startup_stderr())

    def test_startup_is_silent_about_the_network_when_it_is_set(self):
        self.assertNotIn("--network", self.startup_stderr("--network", "devnet"))


class NonceTests(FaucetTestCase):
    def test_two_drips_in_one_block_sign_distinct_nonces(self):
        # Node has not mined anything yet (confirmed nonce stays 0). Before the fix both sends
        # carry no --nonce and both sign 0: the second is a duplicate of the first.
        f = self.new_faucet()
        self.assertEqual(f.drip(make_address(1), "192.0.2.1")[0], 200)
        self.assertEqual(f.drip(make_address(2), "192.0.2.2")[0], 200)
        nonces = [argv[argv.index("--nonce") + 1] for argv in self.wallet.send_argvs()]
        self.assertEqual(nonces, ["0", "1"])

    def test_faucet_passes_its_network_to_send(self):
        f = self.new_faucet(network="devnet")
        f.drip(make_address(3), "192.0.2.3")
        argv = self.wallet.send_argvs()[0]
        self.assertEqual(argv[argv.index("--network") + 1], "devnet")

    def sent_nonces(self) -> list[str]:
        return [argv[argv.index("--nonce") + 1] for argv in self.wallet.send_argvs()]

    def test_a_failed_send_resyncs_the_nonce_from_the_node_before_the_next_drip(self):
        f = self.new_faucet()
        self.assertEqual(f.drip(make_address(4), "192.0.2.4")[0], 200)
        self.wallet.set(fail_send=True)
        self.assertEqual(f.drip(make_address(5), "192.0.2.5")[0], 503)
        self.wallet.set(fail_send=False, confirmed=5)  # the node moved on meanwhile
        self.assertEqual(f.drip(make_address(6), "192.0.2.6")[0], 200)
        self.assertEqual(self.sent_nonces(), ["0", "1", "5"])

    def test_the_faucet_signs_the_node_nonce_when_the_node_is_ahead_of_it(self):
        f = self.new_faucet()
        self.assertEqual(f.drip(make_address(8), "192.0.2.8")[0], 200)  # local next nonce: 1
        self.wallet.set(confirmed=5)  # something else on the same key moved the node on
        self.assertEqual(f.drip(make_address(9), "192.0.2.9")[0], 200)
        self.assertEqual(self.sent_nonces(), ["0", "5"])

    def test_pending_drips_are_kept_ahead_of_the_node_within_the_bound(self):
        clock = FakeClock()
        f = self.new_faucet(clock=clock)
        self.assertEqual(f.drip(make_address(10), "192.0.2.10")[0], 200)
        clock.advance(1)
        self.assertEqual(f.drip(make_address(11), "192.0.2.11")[0], 200)
        self.assertEqual(self.sent_nonces(), ["0", "1"])

    def test_a_pool_drop_is_forgotten_once_the_bound_has_passed(self):
        # Nonces 0 and 1 were accepted as pending but the node lost them (restart, eviction):
        # the node still reports 0. Past the bound the faucet must sign 0 again, not park on 2.
        clock = FakeClock()
        f = self.new_faucet(clock=clock)
        self.assertEqual(f.drip(make_address(12), "192.0.2.12")[0], 200)
        self.assertEqual(f.drip(make_address(13), "192.0.2.13")[0], 200)
        clock.advance(3600)
        self.assertEqual(f.drip(make_address(14), "192.0.2.14")[0], 200)
        self.assertEqual(self.sent_nonces(), ["0", "1", "0"])

    def test_a_failed_nonce_read_sends_nothing_and_leaves_state_unchanged(self):
        f = self.new_faucet()
        self.wallet.set(fail_balance=True)
        status, body = f.drip(make_address(15), "192.0.2.15")
        self.assertEqual(status, 503)
        self.assertIn("nonce", body["error"])
        self.assertEqual(self.wallet.send_argvs(), [])
        self.assertFalse((self.tmp / "state.json").exists())
        self.wallet.set(fail_balance=False)
        self.assertEqual(f.drip(make_address(16), "192.0.2.16")[0], 200)
        self.assertEqual(self.sent_nonces(), ["0"])

    def second_drip_nonce(self, network: str, advance: float) -> str:
        """Nonce signed by a second drip `advance` seconds after a first, on `network`."""
        self.wallet.sends.unlink(missing_ok=True)
        clock = FakeClock()
        f = self.new_faucet(clock=clock, network=network)
        self.assertEqual(f.drip(make_address(30), "192.0.2.30")[0], 200)
        clock.advance(advance)
        self.assertEqual(f.drip(make_address(31), "192.0.2.31")[0], 200)
        return self.sent_nonces()[-1]

    def test_a_pending_drip_is_held_on_a_testnet_block_interval_of_90_seconds(self):
        # testnet's block interval is 90 s: a drip waiting for its block at 60 s is still pending,
        # so the next drip must sign one past it. A flat 30 s bound resets it and collides.
        self.assertEqual(self.second_drip_nonce("testnet", 60), "1")

    def test_a_testnet_pending_drip_is_kept_up_to_six_block_intervals(self):
        self.assertEqual(self.second_drip_nonce("testnet", 540), "1")

    def test_a_testnet_pending_drip_is_forgotten_just_past_six_block_intervals(self):
        self.assertEqual(self.second_drip_nonce("testnet", 540.001), "0")

    def test_a_staging_pending_drip_is_kept_up_to_thirty_seconds(self):
        self.assertEqual(self.second_drip_nonce("staging", 30), "1")

    def test_a_staging_pending_drip_is_forgotten_just_past_thirty_seconds(self):
        self.assertEqual(self.second_drip_nonce("staging", 30.001), "0")

    def test_a_failed_send_leaves_the_pending_drips_unchanged(self):
        # The pending map is committed only when the send succeeds; a refused drip must not
        # forget the drips still waiting in the mempool.
        clock = FakeClock()
        f = self.new_faucet(clock=clock, network="staging")
        self.assertEqual(f.drip(make_address(32), "192.0.2.32")[0], 200)
        clock.advance(25)
        self.assertEqual(f.drip(make_address(33), "192.0.2.33")[0], 200)
        before = dict(f._pending)
        clock.advance(6)  # the oldest pending drip is now past its bound
        self.wallet.set(fail_send=True)
        self.assertEqual(f.drip(make_address(34), "192.0.2.34")[0], 503)
        self.assertEqual(f._pending, before)

    def test_a_send_that_exits_zero_without_success_is_not_a_drip(self):
        # The exit code alone is not the node's answer: a wallet that exits 0 on another status must
        # not cost the address its cooldown, the IP its share, or the day its budget.
        f = self.new_faucet()
        self.wallet.set(send_status="QUEUE_FULL")
        with mock.patch.object(sys, "stderr", io.StringIO()):
            status, body = f.drip(make_address(37), "192.0.2.37")
        self.assertEqual((status, body), (503, {"error": "transfer failed"}))
        self.assertEqual(len(self.wallet.send_argvs()), 1, "the wallet was called")
        self.assertFalse((self.tmp / "state.json").exists(), "no drip may be recorded")
        self.assertEqual(f._pending, {})
        self.wallet.set(send_status="SUCCESS")
        self.assertEqual(f.drip(make_address(37), "192.0.2.37")[0], 200, "the address is not in cooldown")
        self.assertEqual(self.sent_nonces(), ["0", "0"])

    def test_pending_drips_age_on_the_monotonic_clock_not_the_wall_clock(self):
        # An NTP step backwards must not make a pending drip look young forever.
        wall, mono = FakeClock(), FakeClock()
        f = self.new_faucet(clock=wall, monotonic=mono, network="staging")
        self.assertEqual(f.drip(make_address(35), "192.0.2.35")[0], 200)
        wall.advance(-3600)
        mono.advance(31)
        self.assertEqual(f.drip(make_address(36), "192.0.2.36")[0], 200)
        self.assertEqual(self.sent_nonces(), ["0", "0"])


class ProbeTests(FaucetTestCase):
    def test_a_failed_startup_probe_is_retried_by_the_first_drip(self):
        self.wallet.set(fail_address=1)  # the startup probe refuses once
        f = self.new_faucet()
        self.assertIsNone(f.faucet_address)
        self.assertEqual(f.drip(make_address(17), "192.0.2.17")[0], 200)
        self.assertEqual(len(self.wallet.send_argvs()), 1)

    def test_a_probe_refused_during_a_drip_is_503_and_the_next_drip_succeeds(self):
        self.wallet.set(fail_address=2)  # the startup probe and the first drip's retry both refuse
        f = self.new_faucet()
        status, body = f.drip(make_address(18), "192.0.2.18")
        self.assertEqual(status, 503)
        self.assertEqual(self.wallet.send_argvs(), [])
        self.assertFalse((self.tmp / "state.json").exists())
        self.assertEqual(f.drip(make_address(19), "192.0.2.19")[0], 200)


class PurgeTests(FaucetTestCase):
    def seed_state(self, **data) -> None:
        now_date = datetime.now(timezone.utc).date().isoformat()
        base = {"version": 1, "dailyBudget": {"date": now_date, "spentBaseUnits": 0},
                "cooldowns": {}, "ipUsage": {}}
        base.update(data)
        (self.tmp / "state.json").write_text(json.dumps(base))

    def test_expired_cooldown_entries_are_purged_when_a_drip_is_recorded(self):
        self.seed_state(cooldowns={"EXPIREDADDR": time.time() - 10_000,
                                   "STILLCOOLING": time.time()})
        self.new_faucet(cooldown_seconds=600).drip(make_address(6), "192.0.2.6")
        cooldowns = json.loads((self.tmp / "state.json").read_text())["cooldowns"]
        self.assertNotIn("EXPIREDADDR", cooldowns)
        self.assertIn("STILLCOOLING", cooldowns)

    def test_a_cooldown_is_purged_exactly_when_it_has_run_out(self):
        clock = FakeClock()
        self.seed_state(cooldowns={"RUNOUTADDR": clock.now - 600, "STILLCOOLING": clock.now - 599})
        f = self.new_faucet(clock=clock, cooldown_seconds=600)
        self.assertEqual(f.state.cooldown_remaining_seconds("RUNOUTADDR", 600), 0.0)
        f.drip(make_address(20), "192.0.2.20")
        cooldowns = self.state_json()["cooldowns"]
        self.assertNotIn("RUNOUTADDR", cooldowns)
        self.assertIn("STILLCOOLING", cooldowns)

    def test_ip_usage_from_an_earlier_day_is_purged(self):
        self.seed_state(ipUsage={"198.51.100.9": {"date": "1999-01-01", "count": 3}})
        self.new_faucet().drip(make_address(7), "192.0.2.7")
        usage = json.loads((self.tmp / "state.json").read_text())["ipUsage"]
        self.assertNotIn("198.51.100.9", usage)


class TrustXffHandlerTests(FaucetTestCase):
    def drip_through_http(self, port: int, xff: str | None) -> tuple[int, dict]:
        conn = http.client.HTTPConnection("127.0.0.1", port, timeout=10)
        conn.request("GET", "/challenge")
        challenge = json.loads(conn.getresponse().read())
        headers = {"Content-Type": "application/json"}
        if xff is not None:
            headers["X-Forwarded-For"] = xff
        body = json.dumps({"address": make_address(21).lower(), "nonce": challenge["nonce"],
                           "solution": "1"})  # difficulty 0 in make_config: any solution passes
        conn.request("POST", "/drip", body=body, headers=headers)
        resp = conn.getresponse()
        return resp.status, json.loads(resp.read())

    def test_trust_xff_keys_the_per_ip_cap_on_the_rightmost_hop(self):
        port = self.serve(self.new_faucet(trust_xff=True))
        self.assertEqual(self.drip_through_http(port, "9.9.9.9, 203.0.113.5")[0], 200)
        self.assertEqual(set(self.state_json()["ipUsage"]), {"203.0.113.5"})

    def test_without_trust_xff_the_socket_peer_is_the_cap_key(self):
        port = self.serve(self.new_faucet())
        self.assertEqual(self.drip_through_http(port, "9.9.9.9, 203.0.113.5")[0], 200)
        self.assertEqual(set(self.state_json()["ipUsage"]), {"127.0.0.1"})


class LogInjectionTests(FaucetTestCase):
    def test_a_request_line_with_control_characters_is_logged_escaped(self):
        port = self.serve(self.new_faucet())
        err = io.StringIO()
        with mock.patch.object(sys, "stderr", err):
            sock = socket.create_connection(("127.0.0.1", port), timeout=5)
            self.addCleanup(sock.close)
            # ESC, DEL and the UTF-8 bytes C2 9B (U+009B, CSI to some terminals; the request line
            # is decoded as latin-1, so the 9B arrives as a C1 control).
            sock.sendall(b"GET /\x1b[2J\xc2\x9bx\x7f HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n")
            while sock.recv(4096):
                pass
        logged = err.getvalue()
        self.assertIn("\\x1b[2J", logged)
        self.assertIn("\\x9b", logged)
        self.assertIn("\\x7f", logged)
        raw_controls = [c for c in logged.rstrip("\n") if c < " " or "\x7f" <= c <= "\x9f"]
        self.assertEqual(raw_controls, [], "a control character reached the log unescaped")


class ErrorBodyTests(FaucetTestCase):
    LEAK = ("java.io.FileNotFoundException: /run/credentials/rhizome-faucet.service/key "
            "(No such file) while contacting http://10.9.8.7:3000/submit")

    def get(self, port: int, path: str) -> tuple[int, str]:
        conn = http.client.HTTPConnection("127.0.0.1", port, timeout=10)
        conn.request("GET", path)
        resp = conn.getresponse()
        return resp.status, resp.read().decode("utf-8")

    def drip(self, port: int) -> tuple[int, str]:
        challenge = json.loads(self.get(port, "/challenge")[1])
        conn = http.client.HTTPConnection("127.0.0.1", port, timeout=10)
        conn.request("POST", "/drip", headers={"Content-Type": "application/json"}, body=json.dumps(
            {"address": make_address(40), "nonce": challenge["nonce"], "solution": "1"}))
        resp = conn.getresponse()
        return resp.status, resp.read().decode("utf-8")

    def test_a_failed_transfer_logs_the_wallet_message_but_does_not_send_it_to_the_client(self):
        self.wallet.set(fail_send=True, fail_message=self.LEAK)
        port = self.serve(self.new_faucet())
        err = io.StringIO()
        with mock.patch.object(sys, "stderr", err):
            status, text = self.drip(port)
        self.assertEqual(status, 503)
        self.assertEqual(json.loads(text), {"error": "transfer failed"})
        for fragment in ("/run/credentials", "10.9.8.7", "FileNotFoundException"):
            self.assertNotIn(fragment, text)
            self.assertIn(fragment, err.getvalue(), "the detail must reach the server-side log")

    def test_status_does_not_name_a_path_or_the_node_url(self):
        port = self.serve(self.new_faucet(node_url="http://10.9.8.7:3000"))
        status, text = self.get(port, "/status")
        self.assertEqual(status, 200)
        for fragment in (str(self.tmp), "faucet.key", "10.9.8.7"):
            self.assertNotIn(fragment, text)


class BodySizeTests(FaucetTestCase):
    def drip_padded_to(self, port: int, size: int) -> tuple[int, dict]:
        """A drip that is valid in every other respect, its JSON padded with spaces to `size` bytes."""
        conn = http.client.HTTPConnection("127.0.0.1", port, timeout=10)
        self.addCleanup(conn.close)
        conn.request("GET", "/challenge")
        nonce = json.loads(conn.getresponse().read())["nonce"]
        body = json.dumps({"address": make_address(41), "nonce": nonce, "solution": "1"}).ljust(size)
        conn.request("POST", "/drip", body=body, headers={"Content-Type": "application/json"})
        resp = conn.getresponse()
        return resp.status, json.loads(resp.read())

    def test_a_drip_body_over_the_limit_is_refused_and_one_at_the_limit_is_served(self):
        port = self.serve(self.new_faucet())
        self.assertEqual(self.drip_padded_to(port, faucet.MAX_DRIP_BODY_BYTES + 1),
                         (400, {"error": "body too large"}))
        self.assertEqual(self.wallet.send_argvs(), [], "an oversized body must not reach the wallet")
        self.assertEqual(self.drip_padded_to(port, faucet.MAX_DRIP_BODY_BYTES)[0], 200)


class ChallengeStoreTests(unittest.TestCase):
    def store(self, cap: int, clock: FakeClock) -> faucet.ChallengeStore:
        return faucet.ChallengeStore(0, 120, max_outstanding=cap, clock=clock)

    def test_the_number_of_outstanding_challenges_is_capped(self):
        store = self.store(3, FakeClock())
        self.assertTrue(all(store.issue() is not None for _ in range(3)))
        self.assertIsNone(store.issue())

    def test_the_default_cap_bounds_a_flood(self):
        store = faucet.ChallengeStore(0, 120, clock=FakeClock())
        issued = sum(store.issue() is not None for _ in range(faucet.MAX_OUTSTANDING_CHALLENGES + 50))
        self.assertEqual(issued, faucet.MAX_OUTSTANDING_CHALLENGES)

    def test_expired_challenges_make_room(self):
        clock = FakeClock()
        store = self.store(2, clock)
        store.issue()
        clock.advance(60)
        store.issue()
        self.assertIsNone(store.issue())
        clock.advance(61)  # the first has expired, the second has not
        self.assertIsNotNone(store.issue())
        self.assertIsNone(store.issue())

    def test_an_issued_challenge_still_verifies_once(self):
        store = self.store(3, FakeClock())
        nonce, _ = store.issue()
        self.assertTrue(store.consume(nonce, "1"))
        self.assertFalse(store.consume(nonce, "1"), "single-use")

    def test_a_consumed_challenge_frees_its_slot(self):
        store = self.store(1, FakeClock())
        nonce, _ = store.issue()
        self.assertIsNone(store.issue())
        self.assertTrue(store.consume(nonce, "1"))
        self.assertIsNotNone(store.issue())

    def test_an_expired_challenge_does_not_verify(self):
        clock = FakeClock()
        store = self.store(3, clock)
        nonce, _ = store.issue()
        clock.advance(121)
        self.assertFalse(store.consume(nonce, "1"))

    def test_an_expired_challenge_does_not_verify_after_the_clock_stepped_back(self):
        # Entries are purged from the oldest end; a backwards step must not let an expired one
        # that sits behind a live one through.
        clock = FakeClock()
        store = self.store(3, clock)
        store.issue()  # A, expires at +120
        clock.advance(-100)
        nonce, _ = store.issue()  # B, expires at +20: earlier than A's, inserted after it
        clock.advance(121)  # now +21: B has expired, A has not
        self.assertFalse(store.consume(nonce, "1"))


class ChallengeEndpointTests(FaucetTestCase):
    def get(self, port: int) -> tuple[int, str]:
        conn = http.client.HTTPConnection("127.0.0.1", port, timeout=10)
        conn.request("GET", "/challenge")
        resp = conn.getresponse()
        return resp.status, resp.read().decode("utf-8")

    def test_at_the_cap_challenge_answers_503_with_a_short_generic_body(self):
        f = self.new_faucet()
        f.challenges = faucet.ChallengeStore(0, 120, max_outstanding=2)
        port = self.serve(f)
        self.assertEqual(self.get(port)[0], 200)
        self.assertEqual(self.get(port)[0], 200)
        status, text = self.get(port)
        self.assertEqual(status, 503)
        self.assertEqual(json.loads(text), {"error": "busy, retry shortly"})


class SocketTimeoutTests(FaucetTestCase):
    def test_a_half_sent_request_is_closed_by_the_server(self):
        port = self.serve(self.new_faucet(), socket_timeout=0.5)
        sock = socket.create_connection(("127.0.0.1", port))
        self.addCleanup(sock.close)
        sock.sendall(b"GET /status HTTP/1.1\r\n")  # never finishes the headers
        sock.settimeout(5)
        try:
            data = sock.recv(1024)
        except socket.timeout:
            self.fail("server kept a half-sent request open: no client socket timeout")
        self.assertEqual(data, b"", "server must close the stalled connection, not answer it")

    def test_a_trickled_request_is_closed_at_a_total_deadline_not_per_read(self):
        # One byte every 0.2 s never trips a 1 s per-read timeout; the request as a whole must
        # still be cut off at its deadline.
        port = self.serve(self.new_faucet(), socket_timeout=1.0)
        sock = socket.create_connection(("127.0.0.1", port))
        self.addCleanup(sock.close)
        sock.sendall(b"GET /status HTTP/1.1\r\nX-Slow: ")
        sock.settimeout(0.2)
        closed = False
        end = time.monotonic() + 5
        while not closed and time.monotonic() < end:
            time.sleep(0.2)
            try:
                sock.sendall(b"a")
            except OSError:
                closed = True
                break
            try:
                closed = sock.recv(1) == b""
            except socket.timeout:
                pass
        self.assertTrue(closed, "server kept a trickled request open past its total deadline")

    def test_the_handler_applies_the_shipped_socket_timeout_by_default(self):
        self.assertEqual(faucet.make_handler(self.new_faucet()).timeout,
                         faucet.CLIENT_SOCKET_TIMEOUT_SECONDS)


class SystemdUnitTests(unittest.TestCase):
    HARDENING = ["NoNewPrivileges", "ProtectSystem", "ProtectHome", "PrivateTmp",
                 "ProtectKernelTunables", "ProtectKernelModules", "ProtectKernelLogs",
                 "ProtectControlGroups", "ProtectClock", "RestrictSUIDSGID", "RestrictRealtime",
                 "LockPersonality", "RemoveIPC", "CapabilityBoundingSet", "RestrictNamespaces",
                 "PrivateDevices", "SystemCallArchitectures", "UMask", "ProtectProc"]

    @staticmethod
    def directives(path: Path) -> dict:
        out = {}
        for line in path.read_text().splitlines():
            stripped = line.strip()
            if stripped and not stripped.startswith("#") and "=" in stripped:
                key, value = stripped.split("=", 1)
                out.setdefault(key, value)
        return out

    @staticmethod
    def exec_start_argv(path: Path) -> list[str]:
        """The ExecStart= command line, with its backslash continuations joined."""
        lines = [line.strip() for line in path.read_text().splitlines()
                 if not line.lstrip().startswith("#")]
        start = next(i for i, line in enumerate(lines) if line.startswith("ExecStart="))
        parts = []
        for line in lines[start:]:
            parts.append(line[len("ExecStart="):] if line.startswith("ExecStart=") else line)
            if not line.endswith("\\"):
                break
        return " ".join(p.rstrip("\\") for p in parts).split()

    def test_exec_start_passes_wallet_bin_and_network(self):
        argv = self.exec_start_argv(FAUCET_UNIT)
        self.assertEqual(argv[argv.index("--network") + 1], "staging")
        self.assertIn("--wallet-bin", argv)
        self.assertTrue(argv[argv.index("--wallet-bin") + 1].startswith("/"))

    def test_the_working_directory_is_the_state_directory(self):
        # A JVM hs_err dump lands in the working directory: it must be the 0750 state directory,
        # as the node's unit pins it, not / under ProtectSystem=strict.
        faucet_unit = self.directives(FAUCET_UNIT)
        self.assertEqual(faucet_unit.get("WorkingDirectory"),
                         "/var/lib/" + faucet_unit["StateDirectory"])

    def test_hardening_directives_match_the_node_unit(self):
        node = self.directives(NODE_UNIT)
        faucet_unit = self.directives(FAUCET_UNIT)
        for key in self.HARDENING:
            self.assertEqual(faucet_unit.get(key), node.get(key), key)


class AddressChecksumVectorTests(unittest.TestCase):
    """faucet.is_valid_address agrees with the shared checksum vectors that the Java
    (BrowserWalletVectorTest) and dashboard (run.js) tests also check (L39)."""

    VECTORS = HERE.parents[2] / "app-node" / "src" / "test" / "resources" / "dashboard-harness" / "address-checksum-vectors.json"

    def test_is_valid_address_agrees_with_the_shared_vectors(self):
        for vector in json.loads(self.VECTORS.read_text(encoding="utf-8"))["vectors"]:
            self.assertEqual(faucet.is_valid_address(vector["address"]), vector["valid"], vector["note"])


if __name__ == "__main__":
    unittest.main()
