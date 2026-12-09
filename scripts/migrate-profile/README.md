# Move a profile to Munia

Use this tool if you want to bring your settings, dictionary, presets, downloaded models and API keys from a previous installation. Running Munia by itself does not import the previous profile. Current Windows installations that already use the Munia profile and credential service can continue using them in place.

Download this folder from the release branch and keep its files together. Install the new Munia app, quit all versions of it, and run the commands below as your usual user. Python 3.9 or newer is required. The first command previews the plan. The second makes changes only if you pass the apply flag.

## macOS

```sh
bash migrate.sh --app /Applications/Munia.app
bash migrate.sh --app /Applications/Munia.app --apply
```

Use your actual bundle path if it differs. The script copies the profile, WebKit storage, and logs and updates the app's login plist when present. The new app uses the copied login preference. A previous app login plist with a different name is retired after a successful copy. A separately installed local speech server and its login item are outside this migration.

If the new app already created a profile, or the dry run lists another existing destination such as a login item, review the paths and add `--replace` to the apply command. This backs up and replaces those files. The previous profile remains on disk. The script reports the backup folder and records the original and new paths in `paths.json`. The copy needs room for the backup and another copy of your models. Grant Accessibility and Microphone access to Munia again in System Settings when needed.

The script copies application items from the previous Keychain service to Munia. It uses the default Keychain unless you supply `--keychain` with a different file. Authorize the `security` prompt if macOS asks to read an existing item. The previous items stay in Keychain and existing destination credentials win. Use `--skip-credentials` if you prefer to re-enter keys in Munia.

## Windows

```powershell
.\migrate.ps1
.\migrate.ps1 -Apply
```

Run this from PowerShell as the user whose profile you are moving. If script execution is restricted, use the Python entry point directly with `py -3 migrate.py --platform windows --apply`. The script looks for the older identity in Roaming AppData and the corresponding WebView2 data in Local AppData. Use `-Replace` to back up and replace existing destinations or `-SkipCredentials` to omit Credential Manager. The script copies matching generic credentials through the Windows Credential Manager API. It retains the old items and preserves existing destination items. [Microsoft Credential Manager API](https://learn.microsoft.com/windows/win32/api/wincred/nf-wincred-credwritew)

## Development and Relay builds

Use `--profile dev`, `--profile relay-dev`, or the full profile suffix for a preview.
Use `-Profile` on PowerShell. Quit both builds and run the commands without the apply flag
first. Keep the preview suffix identical to the new bundle's suffix.

macOS:

```sh
bash migrate.sh --profile relay-dev --app "/Applications/Munia Dev Relay.app"
bash migrate.sh --profile relay-dev --app "/Applications/Munia Dev Relay.app" --apply
bash migrate.sh --profile relay-dev.ui-preview.field-test
bash migrate.sh --profile relay-dev.ui-preview.field-test --apply
```

Windows:

```powershell
.\migrate.ps1 -Profile relay-dev
.\migrate.ps1 -Profile relay-dev -Apply
.\migrate.ps1 -Profile relay-dev.ui-preview.field-test
.\migrate.ps1 -Profile relay-dev.ui-preview.field-test -Apply
```

The Relay copy includes settings, host approvals, paired hosts, identity keys, account
registration metadata and relay certificates. The script adjusts a saved absolute host
key path only when it points inside the moved profile. It copies a preview's isolated log
folder. Standard Relay's Windows log file stays at its existing path. The macOS Relay log
folder may require `--replace` because the old and new filenames live in the same directory.
The original logs are backed up.

The existing `Munia Dev Relay` credential service holds the provider keys and Koel Cloud
session and stays in place. Launch the renamed field preview with `--reuse-relay-credentials`
to use that service. Credentials stored only in a previous temporary UI preview's memory
cannot be copied. Expired or revoked sessions require signing in again.

On failure, leave both the previous profile and the printed backup folder in place. Correct the reported problem and run a dry run again before retrying. If the process was interrupted, remove the empty `.in-progress` folder under the backup directory after confirming the migration is no longer running. The script does not change the updater, operate on exported files, or start the app for you.
