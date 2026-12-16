import json
import os
from pathlib import Path
import plistlib
import shutil
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

from migrate import SECURITY, check_closed, mac_credentials, profile_for, read_keychain_value

HERE = Path(__file__).resolve().parent


def write(path, data):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(data, encoding="utf-8")


class MigrationTest(unittest.TestCase):
    def setUp(self):
        fixture = tempfile.TemporaryDirectory(prefix="profile-migration-test-")
        self.addCleanup(fixture.cleanup)
        self.root = Path(fixture.name).resolve()
        self.base = self.root / "Library/Application Support"
        self.environment = dict(os.environ, HOME=str(self.root))

    def run_script(self, command, succeeds=True):
        result = subprocess.run(command, env=self.environment, capture_output=True, text=True, timeout=25)
        self.assertEqual(result.returncode == 0, succeeds, result.stdout + result.stderr)
        return result.stdout + result.stderr

    @unittest.skipUnless(sys.platform == "darwin", "Requires macOS and Security.framework")
    def test_mac_profile_backup_and_real_temporary_keychain(self):
        old = self.base / "dev.oratype.mac"
        new = self.base / "dev.koelony.munia"
        write(old / "settings.json", '{"fixture": true}')
        write(old / "models" / "sample.bin", "model bytes")
        write(old / "oratype.db", "sqlite fixture")
        write(old / "oratype.db-wal", "wal fixture")
        write(self.root / "Library/WebKit/dev.oratype.mac/storage", "web data")
        write(self.root / "Library/Logs/OraType/oratype.log", "old log")
        agent = self.root / "Library/LaunchAgents/Munia.plist"
        agent.parent.mkdir(parents=True)
        plist = {"Label": "Munia", "ProgramArguments": ["/Applications/Munia.app/Contents/MacOS/oratype"]}
        agent.write_bytes(plistlib.dumps(plist))
        app = self.root / "Applications/Munia with spaces.app"
        write(app / "Contents/MacOS/munia", "fixture executable")
        info = {"CFBundleIdentifier": "dev.koelony.munia", "CFBundleExecutable": "munia"}
        (app / "Contents/Info.plist").write_bytes(plistlib.dumps(info))

        keychain = str(self.root / "fixture.keychain-db")
        subprocess.run([SECURITY, "create-keychain", "-p", "fixture", keychain], check=True, capture_output=True)
        self.addCleanup(subprocess.run, [SECURITY, "delete-keychain", keychain], check=True, capture_output=True)
        service = "OraType"
        # Includes non-ASCII bytes so the CLI must preserve the binary value, not its displayed hex.
        payload = b'{"version":1,"secretKind":"apiKey","value":"sample-\xe9\xa6\x99","updatedAt":"fixture"}'
        for name in ("stt.fixture.api_key", "stt.kept.api_key", "unrelated.fixture.api_key"):
            subprocess.run([SECURITY, "add-generic-password", "-a", name, "-s", service, "-X",
                            payload.hex(), keychain], check=True, capture_output=True)
        key = "stt.fixture.api_key"
        subprocess.run([SECURITY, "add-generic-password", "-a", "stt.kept.api_key", "-s", "Munia",
                        "-X", b"keep current".hex(), keychain], check=True, capture_output=True)
        cmd = ["bash", str(HERE / "migrate.sh"), "--app", str(app), "--keychain", keychain]
        self.assertIn("Dry run", self.run_script(cmd))
        self.assertFalse(new.exists())
        self.assertFalse((self.base / "Munia Migration Backups").exists())
        write(new / "settings.json", '{"fresh":true}')
        self.assertIn("Refusing", self.run_script([*cmd, "--apply"], succeeds=False))
        self.assertEqual((new / "settings.json").read_text(), '{"fresh":true}')
        result = self.run_script([*cmd, "--apply", "--replace"])
        self.assertIn("1 credential items", result)
        self.assertNotIn("sample-", result)
        self.assertEqual((new / "munia.db").read_text(), "sqlite fixture")
        self.assertEqual((new / "munia.db-wal").read_text(), "wal fixture")
        self.assertEqual((new / "models/sample.bin").read_text(), "model bytes")
        self.assertEqual((new / "settings.json").read_text(), '{"fixture": true}')
        self.assertEqual((self.root / "Library/WebKit/dev.koelony.munia/storage").read_text(), "web data")
        self.assertEqual((self.root / "Library/Logs/Munia/munia.log").read_text(), "old log")
        self.assertEqual(plistlib.loads(agent.read_bytes())["ProgramArguments"][0], str(app / "Contents/MacOS/munia"))
        self.assertTrue(old.exists())
        backup = next((self.base / "Munia Migration Backups").iterdir())
        self.assertEqual((backup / "0-previous-destination/settings.json").read_text(), '{"fresh":true}')
        self.assertEqual(mac_credentials(keychain, [service], "fixture helper verification", None), 2)
        self.assertEqual(read_keychain_value(key, "fixture helper verification", keychain), payload)
        self.assertEqual(read_keychain_value(key, service, keychain), payload)
        self.assertEqual(read_keychain_value("stt.kept.api_key", "Munia", keychain), b"keep current")

    @unittest.skipUnless(sys.platform == "darwin", "Requires macOS and Security.framework")
    def test_mac_relay_profiles_keep_identity_and_shared_session(self):
        logs = self.root / "Library/Logs/Munia Dev Relay"
        keychain = str(self.root / "relay-fixture.keychain-db")
        subprocess.run([SECURITY, "create-keychain", "-p", "fixture", keychain], check=True, capture_output=True)
        self.addCleanup(subprocess.run, [SECURITY, "delete-keychain", keychain], check=True, capture_output=True)
        service = "Munia Dev Relay"
        account = "account-dev.https://example.test.api_key"
        session = b'{"version":1,"secretKind":"apiKey","value":"synthetic session"}'
        subprocess.run([SECURITY, "add-generic-password", "-a", account, "-s", service,
                        "-X", session.hex(), keychain], check=True, capture_output=True)
        for suffix in ("relay-dev", "relay-dev.ui-preview.fixture"):
            with self.subTest(profile=suffix):
                old_id = f"dev.oratype.mac.{suffix}"
                new_id = f"dev.koelony.munia.{suffix}"
                old, new = self.base / old_id, self.base / new_id
                self.create_relay_profile(old)
                write(self.root / "Library/WebKit" / old_id / "session", "web state")
                standard = suffix == "relay-dev"
                source, destination = (logs, logs) if standard else (logs / old_id, logs / new_id)
                write(source / "oratype.log.1", "previous log")
                if standard:
                    write(logs / "munia.log.1", "current log")
                command = ["bash", str(HERE / "migrate.sh"), "--profile", suffix, "--keychain", keychain]
                self.assertIn("Dry run", self.run_script(command))
                self.assertFalse(new.exists())
                result = self.run_script([*command, "--apply"])
                self.assertIn("0 credential items", result)
                self.assert_relay_profile(old, new)
                self.assertEqual((self.root / "Library/WebKit" / new_id / "session").read_text(), "web state")
                self.assertEqual(read_keychain_value(account, service, keychain), session)
                if standard:
                    self.assertEqual((logs / "oratype.log.1").read_text(), "previous log")
                    self.assertEqual((logs / "munia.log.1").read_text(), "current log")
                    backup = next((self.base / "Munia Migration Backups").iterdir())
                    self.assertEqual((backup / "0-source/relay-host.key").read_bytes(),
                                     (old / "relay-host.key").read_bytes())
                else:
                    self.assertEqual((destination / "munia.log.1").read_text(), "previous log")

    def test_mac_process_check_matches_bundle_metadata_not_executable_name(self):
        def bundle(name, identifier):
            executable = self.root / f"{name}.app/Contents/MacOS/munia"
            write(executable, "test executable")
            plist = executable.parent.parent / "Info.plist"
            plist.write_bytes(plistlib.dumps({"CFBundleIdentifier": identifier}))
            return str(executable)

        stable = bundle("Munia", "dev.koelony.munia")
        old = bundle("Previous Relay", "dev.oratype.mac.relay-dev")
        new = bundle("Munia Dev Relay", "dev.koelony.munia.relay-dev")
        preview = bundle("Test Preview", "dev.koelony.munia.relay-dev.ui-preview.fixture")
        malformed = bundle("Malformed Fixture", "unused")
        (Path(malformed).parent.parent / "Info.plist").write_bytes(b"<?xml version='1.0'?><plist>")
        relay_profile = profile_for("relay-dev")
        preview_profile = profile_for("relay-dev.ui-preview.fixture")

        for running in (old, new, preview):
            with self.subTest(running=running), patch(
                "migrate.subprocess.check_output", return_value=f"{malformed}\n{stable}\n{running}\n"
            ):
                blocked, allowed = (preview_profile, relay_profile) if running == preview else (
                    relay_profile, preview_profile
                )
                check_closed("mac", allowed)
                with self.assertRaisesRegex(ValueError, "selected profile"):
                    check_closed("mac", blocked)

    def test_windows_process_check_uses_only_the_selected_bundle_mutexes(self):
        profile = profile_for("relay-dev.ui-preview.fixture")
        names = {"dev.koelony.munia.relay-dev.ui-preview.fixture-sim",
                 "dev.oratype.mac.relay-dev.ui-preview.fixture-sim",
                 "dev.typelite.mac.relay-dev.ui-preview.fixture-sim"}
        for running in ("dev.koelony.munia-sim", "dev.koelony.munia.relay-dev-sim", *sorted(names)):
            with self.subTest(running=running), patch("migrate.os.name", "nt"), patch(
                "migrate.windows_mutex_exists", side_effect=lambda name: name == running
            ) as probe:
                if running in names:
                    with self.assertRaisesRegex(ValueError, "selected profile"):
                        check_closed("windows", profile)
                else:
                    check_closed("windows", profile)
                    self.assertEqual({call.args[0] for call in probe.call_args_list}, names)

    def create_relay_profile(self, path):
        write(path / "settings.json", '{"fixture":true}')
        write(path / "relay-host.key", "test host key")
        write(path / "relay-account.key", "test account key")
        write(path / "relay-client.key", "test client key")
        write(path / "relay-client.json", '{"selected": "fixture"}')
        write(path / "relay-ca.der", "test trust material")
        write(path / "relay-host.json", json.dumps({"identity": str(path / "relay-host.key"), "enabled": True}))

    def assert_relay_profile(self, old, new):
        for name in ("settings.json", "relay-host.key", "relay-account.key", "relay-client.key",
                     "relay-client.json", "relay-ca.der"):
            self.assertEqual((new / name).read_bytes(), (old / name).read_bytes(), name)
        self.assertEqual(json.loads((new / "relay-host.json").read_text()),
                         {"identity": str(new / "relay-host.key"), "enabled": True})

    def test_windows_standard_relay_keeps_its_existing_log_folder(self):
        roaming, local = self.root / "roaming", self.root / "local"
        old = roaming / "dev.oratype.mac.relay-dev"
        new = roaming / "dev.koelony.munia.relay-dev"
        self.create_relay_profile(old)
        log = local / "Munia Dev/Logs/munia.log"
        write(log, "standard Relay log")
        command = [sys.executable, str(HERE / "migrate.py"), "--platform", "windows",
                   "--roaming", str(roaming), "--local", str(local), "--profile", "relay-dev", "--skip-credentials"]
        self.assertIn("Copied 1 profile paths", self.run_script([*command, "--apply"]))
        self.assert_relay_profile(old, new)
        self.assertEqual(log.read_text(), "standard Relay log")

    def test_windows_relay_preview_and_restore_over_powershell(self):
        pwsh = shutil.which("pwsh") or shutil.which("powershell")
        if not pwsh:
            self.skipTest("PowerShell is not installed")
        roaming, local = self.root / "Roaming AppData", self.root / "Local AppData"
        suffix = ".relay-dev.ui-preview.fixture"
        old = roaming / f"dev.oratype.mac{suffix}"
        new = roaming / f"dev.koelony.munia{suffix}"
        self.create_relay_profile(old)
        preview_logs = local / "Munia Dev/Logs"
        write(preview_logs / old.name / "munia.log", "old preview log")
        write(preview_logs / old.name / "munia.log.1", "old rotated preview log")
        write(preview_logs / "munia.log", "standard Relay log")
        write(local / f"dev.oratype.mac{suffix}" / "EBWebView/storage", "webviews")
        write(roaming / "dev.koelony.munia/settings.json", "current stable profile")
        cmd = [pwsh, "-NoProfile", "-File", str(HERE / "migrate.ps1"),
               "-Profile", suffix[1:], "-Roaming", str(roaming), "-Local", str(local), "-SkipCredentials"]
        self.assertIn("Dry run", self.run_script(cmd))
        self.assertFalse(new.exists())
        self.run_script([*cmd, "-Apply"])
        self.assert_relay_profile(old, new)
        self.assertEqual((preview_logs / new.name / "munia.log").read_text(), "old preview log")
        self.assertEqual((preview_logs / new.name / "munia.log.1").read_text(), "old rotated preview log")
        self.assertEqual((preview_logs / "munia.log").read_text(), "standard Relay log")
        self.assertEqual((local / f"dev.koelony.munia{suffix}" / "EBWebView/storage").read_text(), "webviews")
        self.assertTrue(old.exists())
        self.assertEqual((roaming / "dev.koelony.munia/settings.json").read_text(), "current stable profile")
        self.assertIn("Refusing", self.run_script([*cmd, "-Apply"], succeeds=False))
        self.run_script([*cmd, "-Apply", "-Replace"])


if __name__ == "__main__":
    unittest.main()
