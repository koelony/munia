import json
import os
from pathlib import Path
import plistlib
import shutil
import subprocess
import sys
import tempfile
import unittest

from migrate import SECURITY, mac_credentials, read_keychain_value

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

    def test_windows_relay_preview_and_restore_over_powershell(self):
        pwsh = shutil.which("pwsh") or shutil.which("powershell")
        if not pwsh:
            self.skipTest("PowerShell is not installed")
        roaming, local = self.root / "Roaming AppData", self.root / "Local AppData"
        suffix = ".relay-dev.ui-preview.fixture"
        old = roaming / f"dev.oratype.mac{suffix}"
        new = roaming / f"dev.koelony.munia{suffix}"
        write(old / "settings.json", '{"fixture":true}')
        write(old / "relay-host.key", "fake key bytes")
        write(old / "relay-account.key", "fake account identity")
        write(old / "relay-host.json", json.dumps({"identity": str(old / "relay-host.key")}))
        write(local / f"dev.oratype.mac{suffix}" / "EBWebView/storage", "webviews")
        write(roaming / "dev.koelony.munia/settings.json", "current stable profile")
        cmd = [pwsh, "-NoProfile", "-File", str(HERE / "migrate.ps1"),
               "-Profile", suffix[1:], "-Roaming", str(roaming), "-Local", str(local), "-SkipCredentials"]
        self.assertIn("Dry run", self.run_script(cmd))
        self.assertFalse(new.exists())
        self.run_script([*cmd, "-Apply"])
        self.assertEqual((new / "relay-host.key").read_text(), "fake key bytes")
        self.assertEqual((new / "relay-account.key").read_text(), "fake account identity")
        self.assertEqual(json.loads((new / "relay-host.json").read_text())["identity"], str(new / "relay-host.key"))
        self.assertEqual((local / f"dev.koelony.munia{suffix}" / "EBWebView/storage").read_text(), "webviews")
        self.assertTrue(old.exists())
        self.assertEqual((roaming / "dev.koelony.munia/settings.json").read_text(), "current stable profile")
        self.assertIn("Refusing", self.run_script([*cmd, "-Apply"], succeeds=False))
        self.run_script([*cmd, "-Apply", "-Replace"])


if __name__ == "__main__":
    unittest.main()
