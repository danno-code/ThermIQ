#!/usr/bin/env python3
"""Wireless OTA firmware updater for the ThermIQ M5Stack ATOM Lite relay.

Uploads a compiled PlatformIO firmware binary (default:
.pio/build/m5stack-atom-relay/firmware.bin) over Wi-Fi to the relay's
authenticated HTTP OTA server (port 8032), waits for the board to reboot into
the alternate OTA slot, and verifies the new partition is active.

Examples:
    python3 ota_push.py --host thermiq-atom-12345678.local --status-only
    python3 ota_push.py --host 192.0.2.50 --env m5stack-atom-relay-rssi
"""

import argparse
import json
import os
import re
import sys
import time
import urllib.error
import urllib.request

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
DEFAULT_ENV = "m5stack-atom-relay"
DEFAULT_CONFIG_HPP = os.path.join(SCRIPT_DIR, "include", "relay_config.hpp")
TRAVEL_CONFIG_HPP = os.path.join(SCRIPT_DIR, "include", "relay_travel_config.hpp")
DEFAULT_PORT = 8032


def default_bin_path(env_name: str) -> str:
    return os.path.join(SCRIPT_DIR, ".pio", "build", env_name, "firmware.bin")


def extract_token_from_config(config_path: str) -> str | None:
    """Read THERMIQ_OTA_TOKEN (preferred) or RELAY_TOKEN from relay_config.hpp."""
    if not os.path.isfile(config_path):
        return None
    with open(config_path, encoding="utf-8", errors="ignore") as fh:
        text = fh.read()
    # Ignore single-line comments so commented-out examples are skipped.
    uncommented = "\n".join(
        line.split("//", 1)[0] for line in text.splitlines()
    )
    ota_match = re.search(
        r'#\s*define\s+THERMIQ_OTA_TOKEN\s+"([^"]+)"', uncommented
    )
    if ota_match:
        return ota_match.group(1)
    relay_match = re.search(
        r'\bRELAY_TOKEN\s*\[\s*\]\s*=\s*"([^"]+)"', uncommented
    )
    if relay_match:
        return relay_match.group(1)
    return None


def resolve_token(args: argparse.Namespace) -> str | None:
    if args.token:
        return args.token.strip()
    if args.token_file:
        if not os.path.isfile(args.token_file):
            return None
        with open(args.token_file, encoding="utf-8") as fh:
            return fh.read().strip()
    for env_key in ("THERMIQ_OTA_TOKEN", "THERMIQ_RELAY_TOKEN"):
        val = os.environ.get(env_key, "").strip()
        if val:
            return val
    config_header = args.config_header
    if config_header is None:
        config_header = (
            TRAVEL_CONFIG_HPP
            if "travel" in (args.env or "").lower()
            else DEFAULT_CONFIG_HPP
        )
    return extract_token_from_config(config_header)


def get_status(host: str, port: int, token: str, timeout: float = 5.0):
    url = f"http://{host}:{port}/ota/status"
    req = urllib.request.Request(url, method="GET")
    req.add_header("Authorization", f"Bearer {token}")
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            return json.loads(resp.read().decode("utf-8")), None
    except urllib.error.HTTPError as exc:
        body = exc.read().decode("utf-8", errors="ignore")[:200]
        return None, f"HTTP {exc.code}: {body}"
    except Exception as exc:  # noqa: BLE001
        return None, str(exc)


def upload_ota(host: str, port: int, token: str, fw_bytes: bytes, timeout: float = 90.0):
    url = f"http://{host}:{port}/ota"
    req = urllib.request.Request(url, data=fw_bytes, method="POST")
    req.add_header("Authorization", f"Bearer {token}")
    req.add_header("Content-Type", "application/octet-stream")
    req.add_header("Content-Length", str(len(fw_bytes)))
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            raw = resp.read().decode("utf-8")
            return json.loads(raw) if raw else {}, None
    except urllib.error.HTTPError as exc:
        body = exc.read().decode("utf-8", errors="ignore")[:200]
        return None, f"HTTP {exc.code}: {body}"
    except Exception as exc:  # noqa: BLE001
        msg = str(exc).lower()
        if any(k in msg for k in ("reset", "closed", "eof", "aborted")):
            return {"status": "rebooting"}, None
        return None, str(exc)


def validate_firmware_bytes(fw_bytes: bytes) -> str | None:
    if not fw_bytes:
        return "Firmware binary is empty"
    if fw_bytes[0] != 0xE9:
        return "Invalid ESP32 image magic (expected 0xE9)"
    return None


def push_firmware(
    host: str,
    port: int,
    token: str,
    fw_bytes: bytes,
    wait_secs: float = 75.0,
) -> bool:
    st, err = get_status(host, port, token)
    if err:
        print(f"{host} UNREACHABLE  {err}")
        return False

    max_sz = int(st.get("max_size", 0))
    old_part = st.get("running_partition", "?")
    old_ver = st.get("version", "?")
    if max_sz and len(fw_bytes) > max_sz:
        print(
            f"{host} TOO LARGE    binary={len(fw_bytes)} B > max_size={max_sz} B "
            "(flash partitions_ota_4mb.csv over USB once to expand OTA slots)"
        )
        return False

    print(
        f"{host} UPLOADING    {len(fw_bytes) / 1024:.1f} KB "
        f"(current: v{old_ver} on {old_part}, slot max {max_sz // 1024} KB)..."
    )
    _, err = upload_ota(host, port, token, fw_bytes)
    if err:
        print(f"{host} FAILED       {err}")
        return False

    print(f"{host} SENT         waiting up to {int(wait_secs)}s for reboot + verification...")
    time.sleep(5)
    deadline = time.time() + wait_secs
    last_state = None
    while time.time() < deadline:
        st2, _ = get_status(host, port, token, timeout=4.0)
        if st2:
            new_part = st2.get("running_partition", "?")
            ota_state = st2.get("ota_state", "?")
            new_ver = st2.get("version", "?")
            last_state = (new_ver, new_part, ota_state)
            if new_part != old_part:
                if ota_state == "valid":
                    print(f"{host} VERIFIED     v{new_ver} running on {new_part} (ota_state=valid)")
                    return True
                if ota_state in ("none", "new", "undefined"):
                    print(f"{host} RUNNING      v{new_ver} on {new_part} (ota_state={ota_state})")
                    return True
        time.sleep(3)

    print(f"{host} UNCONFIRMED  last seen={last_state}")
    return False


def build_parser() -> argparse.ArgumentParser:
    ap = argparse.ArgumentParser(
        description="Wireless OTA firmware updater for the ThermIQ ATOM Lite relay"
    )
    ap.add_argument(
        "--host",
        required=True,
        help="Relay IP address or mDNS hostname (e.g. thermiq-atom-12345678.local)",
    )
    ap.add_argument(
        "--port",
        type=int,
        default=DEFAULT_PORT,
        help=f"OTA HTTP port (default: {DEFAULT_PORT})",
    )
    ap.add_argument(
        "--env",
        default=DEFAULT_ENV,
        help=f"PlatformIO environment name for default --bin (default: {DEFAULT_ENV})",
    )
    ap.add_argument(
        "--bin",
        default=None,
        help="Path to firmware .bin (defaults to .pio/build/<env>/firmware.bin)",
    )
    ap.add_argument(
        "--token",
        default=None,
        help="Bearer token (prefer env THERMIQ_OTA_TOKEN / THERMIQ_RELAY_TOKEN or relay_config.hpp)",
    )
    ap.add_argument(
        "--token-file",
        default=None,
        help="Path to file containing Bearer token",
    )
    ap.add_argument(
        "--config-header",
        default=None,
        help="Path to local gitignored relay config header to auto-read token (defaults by --env)",
    )
    ap.add_argument(
        "--status-only",
        action="store_true",
        help="Query /ota/status without uploading firmware",
    )
    ap.add_argument(
        "--wait",
        type=float,
        default=75.0,
        help="Seconds to wait for reboot verification (default: 75)",
    )
    return ap


def main(argv: list[str] | None = None) -> int:
    args = build_parser().parse_args(argv)
    token = resolve_token(args)
    if not token or len(token) < 32:
        print(
            "OTA token not found or shorter than 32 characters. "
            "Set THERMIQ_OTA_TOKEN / THERMIQ_RELAY_TOKEN, pass --token-file, "
            "or configure include/relay_config.hpp.",
            file=sys.stderr,
        )
        return 2

    if args.status_only:
        st, err = get_status(args.host, args.port, token)
        if err:
            print(f"{args.host} UNREACHABLE  {err}", file=sys.stderr)
            return 1
        print(
            f"{args.host} v{st.get('version', '?')} part={st.get('running_partition', '?')} "
            f"next={st.get('next_partition', '?')} state={st.get('ota_state', '?')} "
            f"max={int(st.get('max_size', 0)) // 1024} KB "
            f"rssi={st.get('rssi_dbm', '?')} dBm uptime={st.get('uptime_s', '?')}s "
            f"mdns={st.get('mdns_host', '?')}"
        )
        return 0

    bin_path = args.bin or default_bin_path(args.env)
    if not os.path.isfile(bin_path):
        print(f"Firmware binary not found: {bin_path}", file=sys.stderr)
        return 2

    with open(bin_path, "rb") as fh:
        fw_bytes = fh.read()
    err = validate_firmware_bytes(fw_bytes)
    if err:
        print(f"{bin_path}: {err}", file=sys.stderr)
        return 2

    ok = push_firmware(args.host, args.port, token, fw_bytes, wait_secs=args.wait)
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
