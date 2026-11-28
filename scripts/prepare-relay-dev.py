#!/usr/bin/env python3
"""Copy installed Munia's app settings into the isolated Relay Dev bundle namespace."""

import argparse
import ipaddress
import json
import os
from pathlib import Path
import tempfile

STABLE_ID = "dev.oratype.mac"
RELAY_DEV_ID = "dev.oratype.mac.relay-dev"


def save_private_json(path, value):
    with tempfile.NamedTemporaryFile(mode="w", dir=path.parent, delete=False) as output:
        temporary = Path(output.name)
        json.dump(value, output, ensure_ascii=False, indent=2)
    try:
        os.replace(temporary, path)
    finally:
        temporary.unlink(missing_ok=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--bind-ip", type=ipaddress.IPv4Address, required=True)
    parser.add_argument("--port", type=int, default=42179)
    parser.add_argument("--client-id", required=True)
    parser.add_argument("--identity", type=Path, required=True)
    args = parser.parse_args()

    if not 0 < args.port < 65536 or args.bind_ip.is_unspecified or args.bind_ip.is_multicast:
        parser.error("expected a concrete LAN socket")
    if len(args.client_id) != 64 or any(c not in "0123456789abcdef" for c in args.client_id):
        parser.error("expected a full lowercase hex client Endpoint ID")
    identity = args.identity.resolve()
    info = identity.stat()
    if not identity.is_file() or info.st_size != 32 or info.st_mode & 0o077:
        parser.error("expected an owner-only 32-byte Host identity")

    app_support = Path.home() / "Library/Application Support"
    original = json.loads((app_support / STABLE_ID / "settings.json").read_text())
    config = original["app_config"]
    source_id = config["active_speech_preset_id"]
    preset = next((p for p in config["speech_presets"] if p["id"] == source_id), None)
    if (
        not preset
        or preset.get("kind", "openai_compatible") != "openai_compatible"
        or "pc" not in preset["name"].casefold()
        or not preset["base_url"]
        or not preset["model"]
    ):
        parser.error("installed Munia's active Speech preset must point to the authorized PC")

    for key in ("auto_start", "auto_update", "start_minimized", "measure_typing_speed"):
        config[key] = False
    config["show_in_dock"] = True
    config["hands_free"]["enabled"] = False

    dest = app_support / RELAY_DEV_ID
    dest.mkdir(mode=0o700, exist_ok=True)
    if dest.is_symlink() or dest.stat().st_mode & 0o077:
        parser.error("Relay Dev requires a private directory")
    dev_identity = dest / "relay-host.key"
    key = identity.read_bytes()
    if dev_identity.exists() or dev_identity.is_symlink():
        if (
            dev_identity.is_symlink()
            or dev_identity.stat().st_mode & 0o077
            or dev_identity.read_bytes() != key
        ):
            parser.error("Relay Dev already has a different or nonprivate Host identity")
    else:
        fd = os.open(dev_identity, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
        with os.fdopen(fd, "wb") as output:
            output.write(key)
    save_private_json(
        dest / "settings.json",
        {"app_config": config, "onboarding_completed": original.get("onboarding_completed", False)},
    )
    save_private_json(
        dest / "relay-host.json",
        {
            "bind": f"{args.bind_ip}:{args.port}",
            "identity": str(dev_identity),
            "allowed_client": args.client_id,
            "speech_preset_id": source_id,
        },
    )
    print("Copied app settings with active PC Speech and paired one LAN client.")


if __name__ == "__main__":
    main()
