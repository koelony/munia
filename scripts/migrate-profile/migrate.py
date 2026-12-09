"""Copy a previous desktop profile with the apps quit. No imports from the app."""

import argparse
from contextlib import ExitStack
import ctypes
from ctypes import wintypes
from dataclasses import dataclass
from datetime import datetime
import json
import os
from pathlib import Path
import plistlib
import re
import shutil
import subprocess
import sys
import tempfile
from xml.parsers.expat import ExpatError

NEW_ID = "dev.koelony.munia"
# Exact identities and file names on disk in the previous builds.
PREVIOUS = [
    ("dev.oratype.mac", "OraType", "oratype"),
    ("dev.typelite.mac", "Typelite", "typelite"),
]
KEY_PREFIXES = ("stt.", "llm.", "search.", "account-dev.")
SECURITY = "/usr/bin/security"


@dataclass
class Profile:
    suffix: str
    name: str
    old_names: list


@dataclass
class Job:
    source: Path
    destination: Path
    kind: str
    retire: bool = False


def profile_for(value):
    if not re.fullmatch(r"(?:stable|dev|relay-dev)(?:\.[A-Za-z0-9_-]+)*", value):
        raise ValueError("Use stable, dev, relay-dev, or a suffixed dev or Relay profile.")
    flavor, _, preview = value.partition(".")
    if preview and flavor == "stable":
        raise ValueError("Only dev and Relay profiles can have a preview suffix.")
    suffix = "" if flavor == "stable" else f".{value}"
    name = {"stable": "Munia", "dev": "Munia Dev", "relay-dev": "Munia Dev Relay"}[flavor]
    old_names = [
        (prefix + suffix, old + name[len("Munia"):], binary)
        for prefix, old, binary in PREVIOUS
    ]
    return Profile(suffix, name, old_names)


def exists(path):
    return path.exists() or path.is_symlink()


def first(paths):
    return next((p for p in paths if exists(p)), None)


def mac_jobs(profile, library):
    new_id = NEW_ID + profile.suffix
    support = library / "Application Support"
    selected = next((entry for entry in profile.old_names if exists(support / entry[0])), None)
    if selected is None:
        return [], None
    old_id, old_name, binary = selected
    jobs = [Job(support / old_id, support / new_id, "profile")]
    for folder in ("WebKit", "HTTPStorages"):
        if exists(library / folder / old_id):
            jobs.append(Job(library / folder / old_id, library / folder / new_id, "web storage"))
    logs = library / "Logs"
    current_log = logs / profile.name
    if profile.suffix.count(".") > 1:
        old_log = first([current_log / old_id, logs / old_name / old_id, logs / old_id])
        if old_log is not None:
            jobs.append(Job(old_log, current_log / new_id, "logs"))
        # Previews must never take a shared Relay log folder or login item.
        return jobs, binary
    if any(exists(current_log / f"{binary}.log{ending}") for ending in ("", ".1")):
        # Standard Relay uses this folder across the rename. Leave both log names in place.
        if profile.suffix != ".relay-dev":
            jobs.append(Job(current_log, current_log, "logs"))
    elif exists(logs / old_name):
        jobs.append(Job(logs / old_name, current_log, "logs"))
    agents = library / "LaunchAgents"
    new_agent = agents / f"{profile.name}.plist"
    old_agent = first([agents / f"{old_name}.plist", new_agent])
    if old_agent is not None:
        jobs.append(Job(old_agent, new_agent, "login item", old_agent != new_agent))
    return jobs, binary


def windows_jobs(profile, roaming, local):
    new_id = NEW_ID + profile.suffix
    selected = next(
        (entry for entry in profile.old_names if any(exists(root / entry[0]) for root in (roaming, local))),
        None,
    )
    if selected is None:
        return [], None
    old_id, _, binary = selected
    jobs = [
        Job(root / old_id, root / new_id, kind)
        for root, kind in ((roaming, "profile"), (local, "web storage"))
        if exists(root / old_id)
    ]
    if profile.suffix.startswith(".relay-dev."):
        logs = local / "Munia Dev" / "Logs"
        if exists(logs / old_id):
            jobs.append(Job(logs / old_id, logs / new_id, "logs"))
    # Standard Relay logs on Windows already use the current folder and filenames.
    return jobs, binary


def app_executable(profile, app):
    if app is None:
        raise ValueError("Pass --app with the new Munia app bundle path to migrate the login item.")
    info = plistlib.loads((app / "Contents/Info.plist").read_bytes())
    if info.get("CFBundleIdentifier") != NEW_ID + profile.suffix or info.get("CFBundleExecutable") != "munia":
        raise ValueError("--app must point to the new bundle for the selected profile.")
    exe = app / "Contents/MacOS/munia"
    if not exe.is_file():
        raise ValueError("The new bundle executable is missing.")
    return exe


def rename_files(stage, before, after, suffixes, replace=False):
    for suffix in suffixes:
        old, new = stage / (before + suffix), stage / (after + suffix)
        if exists(old):
            if exists(new) and not replace:
                raise ValueError(f"Both database or log names exist in the old profile: {new.name}")
            old.replace(new)


def prepare(stage, job, profile, binary, exe):
    if job.kind == "profile":
        rename_files(stage, f"{binary}.db", "munia.db", ("", "-wal", "-shm", "-journal"))
        rename_files(stage, f"muted-by-{binary}", "muted-by-munia", ("",))
        host = stage / "relay-host.json"
        if profile.suffix.startswith(".relay-dev") and host.is_file() and not host.is_symlink():
            settings = json.loads(host.read_bytes())
            identity = settings.get("identity")
            if isinstance(identity, str) and Path(identity).is_absolute():
                try:
                    relative = Path(identity).relative_to(job.source)
                except ValueError:
                    pass
                else:
                    if ".." in relative.parts:
                        raise ValueError("The saved host key path escapes the profile.")
                    settings["identity"] = str(job.destination / relative)
                    host.write_text(json.dumps(settings, indent=2) + "\n", encoding="utf-8")
    elif job.kind == "logs":
        # An in-place job backs up the entire log folder before renaming its files.
        rename_files(stage, f"{binary}.log", "munia.log", ("", ".1"), replace=job.source == job.destination)
    elif job.kind == "login item":
        plist = plistlib.loads(stage.read_bytes())
        plist["Label"] = profile.name
        plist["ProgramArguments"][0] = str(exe)
        stage.write_bytes(plistlib.dumps(plist))


def copy_path(source, destination):
    if source.is_symlink():
        raise ValueError("A top-level profile path is a symlink. Resolve it before migrating.")
    if source.is_dir():
        shutil.copytree(source, destination, symlinks=True)
    elif source.is_file():
        shutil.copy2(source, destination)
    else:
        raise ValueError("A migration source is neither a directory nor a regular file.")


def mac_running_bundle_ids():
    # The comm column holds the executable path without command-line arguments or shell quoting.
    paths = subprocess.check_output(["/bin/ps", "-axww", "-o", "comm="], text=True, errors="replace")
    for entry in paths.splitlines():
        executable = Path(entry.strip())
        if not executable.is_absolute() or executable.parent.name != "MacOS":
            continue
        contents = executable.parent.parent
        if contents.name != "Contents" or contents.parent.suffix.lower() != ".app":
            continue
        try:
            info = plistlib.loads((contents / "Info.plist").read_bytes())
        except (OSError, ValueError, ExpatError):
            continue
        if isinstance(info, dict) and isinstance(info.get("CFBundleIdentifier"), str):
            yield info["CFBundleIdentifier"]


def windows_mutex_exists(name):
    kernel = ctypes.WinDLL("kernel32.dll", use_last_error=True)
    kernel.OpenMutexW.argtypes = [wintypes.DWORD, wintypes.BOOL, wintypes.LPCWSTR]
    kernel.OpenMutexW.restype = wintypes.HANDLE
    kernel.CloseHandle.argtypes = [wintypes.HANDLE]
    kernel.CloseHandle.restype = wintypes.BOOL
    handle = kernel.OpenMutexW(0x00100000, False, name)  # SYNCHRONIZE
    if handle:
        kernel.CloseHandle(handle)
        return True
    error = ctypes.get_last_error()
    if error == 2:  # ERROR_FILE_NOT_FOUND
        return False
    if error == 5:  # ERROR_ACCESS_DENIED: a matching mutex exists
        return True
    raise ctypes.WinError(error)


def check_closed(platform, profile):
    identifiers = [NEW_ID + profile.suffix, *(old_id for old_id, _, _ in profile.old_names)]
    if platform == "mac":
        running = any(bundle in identifiers for bundle in mac_running_bundle_ids())
    elif os.name == "nt":
        # Tauri's Windows single-instance plugin creates a mutex named <bundle-id>-sim.
        # Executable filenames alone cannot distinguish the installed profiles.
        running = any(windows_mutex_exists(f"{bundle}-sim") for bundle in identifiers)
    else:
        return  # A fake Windows filesystem test on a different platform.
    if running:
        raise ValueError("Quit the old and new app for the selected profile before applying the migration.")


def read_keychain_value(account, service, keychain):
    result = subprocess.run(
        [SECURITY, "find-generic-password", "-a", account, "-s", service, "-g", keychain],
        capture_output=True,
    )
    if result.returncode:
        raise ValueError("Could not read a Keychain item. Authorize access when prompted and try again.")
    # -g renders binary values as hex and printable values between quotes. Using -w
    # alone would make a hex value indistinguishable from a key made of digits.
    match = re.search(rb'^password: (?:0x([0-9a-fA-F]+)|"(.*)")', result.stderr, re.M)
    if match is None:
        raise ValueError("Keychain returned an unrecognized credential format.")
    return bytes.fromhex(match[1].decode("ascii")) if match[1] else match[2]


def security_quote(value):
    return '"' + str(value).replace("\\", "\\\\").replace('"', '\\"') + '"'


def mac_credentials(keychain, old_services, current, exe):
    if keychain is None:
        output = subprocess.check_output([SECURITY, "default-keychain", "-d", "user"], text=True)
        keychain = output.strip().strip('"')
    keychain = str(keychain)
    dump = subprocess.run([SECURITY, "dump-keychain", keychain], check=True, capture_output=True).stdout
    items = set()
    for record in dump.split(b'\nclass: "genp"\n')[1:]:
        account = re.search(rb'^\s*"acct"<blob>="([^"]+)"', record, re.M)
        service = re.search(rb'^\s*"svce"<blob>="([^"]+)"', record, re.M)
        if account and service:
            name, owner = (x[1].decode("utf-8", errors="replace") for x in (account, service))
            if name.startswith(KEY_PREFIXES) and name.endswith(".api_key"):
                items.add((name, owner))
    count = 0
    for service in old_services:
        for account, owner in sorted(items):
            if owner != service or (account, current) in items:
                continue
            value = read_keychain_value(account, service, keychain)
            args = ["add-generic-password", "-a", account, "-s", current, "-X", value.hex()]
            if exe is not None:
                args += ["-T", exe]
            # Send the secret through stdin, never the command line or terminal output.
            command = " ".join(map(security_quote, [*args, keychain]))
            subprocess.run([SECURITY, "-i"], input=command + "\n", text=True, capture_output=True, check=True)
            written = subprocess.run(
                [SECURITY, "find-generic-password", "-a", account, "-s", current, keychain],
                capture_output=True,
            )
            if written.returncode:
                raise ValueError("Could not verify that the destination Keychain item exists.")
            items.add((account, current))
            count += 1
    return count


class Credential(ctypes.Structure):
    _fields_ = [
        ("flags", wintypes.DWORD), ("kind", wintypes.DWORD),
        ("target", wintypes.LPWSTR), ("comment", wintypes.LPWSTR),
        ("last_written", wintypes.FILETIME), ("size", wintypes.DWORD), ("blob", ctypes.c_void_p),
        ("persist", wintypes.DWORD), ("attribute_count", wintypes.DWORD), ("attributes", ctypes.c_void_p),
        ("alias", wintypes.LPWSTR), ("user", wintypes.LPWSTR),
    ]


def windows_credentials(old_services, current):
    win = ctypes.WinDLL("Advapi32.dll", use_last_error=True)
    pointer = ctypes.POINTER(Credential)
    items = ctypes.POINTER(pointer)()
    count = wintypes.DWORD()
    win.CredEnumerateW.argtypes = [wintypes.LPCWSTR, wintypes.DWORD, ctypes.POINTER(wintypes.DWORD),
                                   ctypes.POINTER(ctypes.POINTER(pointer))]
    win.CredWriteW.argtypes = [pointer, wintypes.DWORD]
    win.CredFree.argtypes = [ctypes.c_void_p]
    added = 0
    # Windows keyring uses <account>.<service> as the target. Only inspect known app namespaces.
    for prefix in KEY_PREFIXES:
        if not win.CredEnumerateW(prefix + "*", 0, ctypes.byref(count), ctypes.byref(items)):
            if ctypes.get_last_error() == 1168:
                continue
            raise ctypes.WinError(ctypes.get_last_error())
        try:
            taken = {items[i].contents.target.lower() for i in range(count.value)}
            for service in old_services:
                end = ".api_key." + service
                for i in range(count.value):
                    old = items[i].contents
                    if old.kind != 1 or not old.target.lower().endswith(end.lower()):
                        continue
                    target = old.target[:-len(service)] + current
                    if target.lower() in taken:
                        continue
                    new = Credential(kind=1, target=target, size=old.size, blob=old.blob,
                                     persist=old.persist, user=old.user)
                    if not win.CredWriteW(ctypes.byref(new), 0):
                        raise ctypes.WinError(ctypes.get_last_error())
                    taken.add(target.lower())
                    added += 1
        finally:
            win.CredFree(items)
    return added


def apply_jobs(jobs, profile, binary, exe, backup, migrate_credentials, replace, platform):
    backup.mkdir(mode=0o700, parents=True, exist_ok=True)
    lock = backup / ".in-progress"
    lock.mkdir(mode=0o700)
    try:
        dated = Path(tempfile.mkdtemp(prefix=datetime.now().strftime("%Y%m%d-%H%M%S-"), dir=backup))
        print(f"Backups: {dated}", flush=True)
        # Preserve all sources and existing destinations before preparing the install.
        prior = set()
        for index, job in enumerate(jobs):
            copy_path(job.source, dated / f"{index}-source")
            if exists(job.destination):
                if not replace:
                    raise ValueError("A destination appeared after the dry run. Review it before replacing.")
                if job.destination != job.source:
                    copy_path(job.destination, dated / f"{index}-previous-destination")
                prior.add(job.destination)
        (dated / "paths.json").write_text(json.dumps(
            [{"source": str(j.source), "destination": str(j.destination)} for j in jobs], indent=2
        ) + "\n", encoding="utf-8")
        with ExitStack() as stack:
            stages = []
            for index, job in enumerate(jobs):
                # Stage on the destination volume so installation is a rename.
                job.destination.parent.mkdir(parents=True, exist_ok=True)
                temp = Path(stack.enter_context(tempfile.TemporaryDirectory(
                    prefix=".munia-migration-", dir=job.destination.parent
                )))
                stage, previous = temp / "new", temp / "previous"
                copy_path(dated / f"{index}-source", stage)
                prepare(stage, job, profile, binary, exe)
                stages.append((job, stage, previous))
            check_closed(platform, profile)
            count = migrate_credentials()
            installed = []
            try:
                for job, stage, previous in stages:
                    if exists(job.destination):
                        if job.destination not in prior:
                            raise ValueError("A destination appeared while preparing the migration.")
                        job.destination.rename(previous)
                    installed.append((job, stage, previous))
                    stage.rename(job.destination)
                for job in jobs:
                    if job.retire:
                        job.source.unlink()
            except (OSError, ValueError):
                for job, stage, previous in reversed(installed):
                    if exists(job.destination):
                        job.destination.rename(stage)
                    if exists(previous):
                        previous.rename(job.destination)
                raise
        return count
    finally:
        lock.rmdir()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--apply", action="store_true", help="perform the copy; default is a dry run")
    parser.add_argument("--replace", action="store_true", help="back up and replace existing destination files")
    parser.add_argument("--profile", default="stable", help="stable, dev, relay-dev, or a full preview suffix")
    parser.add_argument("--app", type=Path, help="macOS path to the new .app, required for a login item")
    parser.add_argument("--keychain", type=Path, help="macOS Keychain file; defaults to the user's default Keychain")
    parser.add_argument("--skip-credentials", action="store_true", help="only migrate files")
    parser.add_argument("--platform", choices=("mac", "windows"),
                        default="windows" if os.name == "nt" else "mac")
    parser.add_argument("--roaming", type=Path, help="Windows Roaming AppData directory")
    parser.add_argument("--local", type=Path, help="Windows Local AppData directory")
    args = parser.parse_args()
    profile = profile_for(args.profile)
    if args.platform == "mac":
        if sys.platform != "darwin":
            raise ValueError("Run the macOS migration on a Mac.")
        library = Path.home() / "Library"
        jobs, binary = mac_jobs(profile, library)
        backup = library / "Application Support/Munia Migration Backups"
    else:
        if os.name != "nt" and not (args.roaming and args.local and args.skip_credentials):
            raise ValueError("Run on Windows or use two explicit fixture directories with --skip-credentials.")
        roaming = args.roaming or Path(os.environ["APPDATA"])
        local = args.local or Path(os.environ["LOCALAPPDATA"])
        jobs, binary = windows_jobs(profile, roaming, local)
        backup = roaming / "Munia Migration Backups"
    for job in jobs:
        print(f"{job.kind}: {job.source} -> {job.destination}")
    conflicts = [job.destination for job in jobs if exists(job.destination)]
    if conflicts:
        print("Existing destinations require --replace. They will be backed up before replacing:")
        for destination in conflicts:
            print(f"  {destination}")
    if not jobs:
        print("No matching previous profile directories. A current Windows profile stays where it is.")
    if not args.apply:
        print("Dry run. No files or credentials changed. Use --apply when ready.")
        return
    if conflicts and not args.replace:
        raise ValueError("Refusing to overwrite existing destinations. Use --replace after reviewing the dry run.")
    check_closed(args.platform, profile)
    exe = app_executable(profile, args.app.resolve() if args.app else None) \
        if args.app or any(job.kind == "login item" for job in jobs) else None
    old_services = [name for _, name, _ in profile.old_names] if not profile.suffix.startswith(".relay-dev") else []

    def migrate_credentials():
        if args.skip_credentials or not old_services:
            return 0
        if args.platform == "mac":
            return mac_credentials(args.keychain, old_services, profile.name, exe)
        return windows_credentials(old_services, profile.name)

    if jobs or not args.skip_credentials and old_services:
        count = apply_jobs(jobs, profile, binary, exe, backup, migrate_credentials, args.replace, args.platform)
    else:
        count = 0
    print(f"Copied {len(jobs)} profile paths and {count} credential items. Existing credentials were kept.")


if __name__ == "__main__":
    try:
        main()
    except subprocess.CalledProcessError:
        sys.exit("Migration stopped because a system command failed. Existing source data and any completed backups remain.")
    except (OSError, ValueError, KeyError) as error:
        sys.exit(f"Migration stopped: {error}")
