# Which permissions does Munia need?

[香港粵語](permissions.zh-HK.md)

**Speech recognition itself needs only the microphone** when you use a downloaded built-in model. Munia also works as a voice keyboard in other apps. On Mac, the default Fn shortcut, typing and automatic paste need extra access. Welcome offers **Skip for now**. Skipping a grant lets you continue setup, but features that need it may fail or ask later. A one-click microphone-only setup is proposed.

## macOS

For the privacy switches below, open **System Settings → Privacy & Security**. Under Automation, expand Munia to see each app it may control. [Apple’s settings guide](https://support.apple.com/guide/mac-help/mchl211c911f/mac)

| Access | What it does | When it comes up | Needed for | If you decline | How to turn it off |
|---|---|---|---|---|---|
| Microphone | Records your voice, including the setup level test | Grant on Welcome or first capture | All voice input | The meter and dictation cannot hear you | Microphone → Munia |
| Accessibility | Listens for and swallows Fn and other special shortcuts, types text and reads selected text or, if enabled, text before the cursor, and helps paste in another app | Welcome or the shortcut/accessibility notice | Default shortcuts and automatic insertion | Fn cannot start a take. Munia cannot type into the field and may offer a Copy button for a completed result | Accessibility → Munia |
| Automation → System Events | Gets the active app and window title for writing style, can return focus to the target, and sends ⌘C/⌘V for selection and paste | Welcome’s Grant button or first use of a protected action, including background app detection | These features | App/window context, selection capture, focus restoration and scripted paste can fail. Recording itself is independent | Automation → Munia → System Events |
| Automation → individual browser | Reads the active tab URL and uses its host name to recognise a website | When you grant browser access from the app’s notice, separately for Safari, Chrome, Edge, Brave or Arc | Optional site-specific style | No URL-based recognition for that browser | Automation → Munia → that browser |
| Clipboard read (where pasteboard privacy is active) | Saves the old clipboard for restoration after automatic paste, or reads a selection copied with ⌘C | macOS may ask on a programmatic read | Optional | Selection fallback and clipboard restoration may fail. Copying a result only writes to the clipboard | Change Munia’s pasteboard access in System Settings after the first alert. [Apple’s explanation](https://developer.apple.com/documentation/appkit/nspasteboard/accessbehavior-swift.enum/default) |
| Launch at login | Starts Munia when you sign in | On by default on a fresh Mac installation. macOS may show a background-item notice | Optional | Open Munia yourself | Munia Settings → System → Launch at login, or macOS General → Login Items |
| Local Network | Connects to a speech or AI server on another machine on your LAN | macOS may ask when you first contact a LAN endpoint | Optional LAN server | That endpoint is unreachable. Downloaded built-in engines still work | Local Network → Munia |
| Keychain item access | Stores or retrieves a configured service’s API key | When managing or using a keyed connection. macOS may ask about an older Typelite item during migration | Optional keyed services | A service needing that key cannot authenticate | Remove the saved key or edit the item’s access in Keychain Access (release service name Munia) |

Munia’s Mac keyboard listener uses an active Accessibility event tap. The audited code contains no separate request for **Input Monitoring**, **Screen Recording** or **Apple Speech Recognition**. Context comes from app/window information, not a screenshot. Opening a downloaded app for the first time is a separate macOS security check.

## Windows desktop

| Access | What it does | When it comes up | Needed for | If blocked | How to turn it off |
|---|---|---|---|---|---|
| Microphone access for desktop apps | Records your voice | Welcome checks Windows privacy settings. The setup meter or first recording tries the device | All voice input | No recording. An administrator’s policy can also block the mic | Settings → Privacy & security → Microphone → Let desktop apps access your microphone (affects other desktop apps too) |
| Startup entry | Starts Munia at sign-in | When you enable Launch at login. Off on a fresh Windows installation | Optional | Open Munia manually | Munia Settings → System → Launch at login, or Windows Settings → Apps → Startup |
| Credential Manager | Saves and retrieves service keys for your Windows user | When configuring or using a keyed provider, normally without a prompt | Optional | The provider cannot authenticate without its key | Remove the key in Munia or its entry in Credential Manager |
| Network | Fetches models, contacts selected services or fetches Ask search results | On download or feature use. No Munia internet-permission dialog | Optional after local model setup | Online features or downloads fail | Select a built-in connection or restrict traffic in Windows Firewall |

Windows uses native keyboard input, clipboard and foreground-window APIs without macOS-style Accessibility or Automation grants. Windows can block input into an elevated app. Use manual copy/paste in that case.

## Android development builds

These rows describe the Kotlin and Koel Cloud development branches targeting Android 16 (API 36). Android’s menu names vary by device.

| Access | What it does | When it comes up | Needed for | If you decline | How to turn it off |
|---|---|---|---|---|---|
| Microphone (RECORD_AUDIO) | Captures speech from the app, Munia Keyboard or the optional bubble | Microphone setup or the first recording attempt | All voice input | Recording cannot start | Settings → Apps → Munia → Permissions → Microphone |
| Munia Keyboard | Lets the selected keyboard insert results into the current text field | When you enable the input method in Android settings and select it | Dictating in other apps | In-app setup and practice are still available | Switch keyboards, then disable Munia under System → Keyboard → On-screen keyboard |
| Floating bubble accessibility service | Checks the active input session and password flags. Reads nearby text during insertion and uses the keyboard connection to insert at the current cursor. Without a keyboard connection, it checks the text and selection of supported plain-text fields. If the input session changes, it offers Copy. This text stays on the device | Choose **Floating bubble** during setup or turn it on in Settings. Munia explains what the service reads before Android's Accessibility settings open. Choose **Not now** to skip it | Optional dictation over another keyboard | The keyboard and in-app dictation still work | Disable the service under Accessibility |
| Microphone foreground service (FOREGROUND_SERVICE, FOREGROUND_SERVICE_MICROPHONE) | Keeps a user-started bubble recording active with an ongoing notification | Tap the bubble to record | Bubble recording | Recording requires microphone access | Stop or cancel the take, or disable the bubble |
| Camera (CAMERA) | Reads a desktop pairing QR code on the phone | When you open the scanner | Optional | Scanning stops. Compatible manual pairing details can be pasted instead | Apps → Munia → Permissions → Camera |
| Internet / LAN (INTERNET) | Downloads models and connects to a paired Relay host. Cloud development builds also support an account route | Granted at install, used when you choose those features | Network features | Without connectivity, downloads and remote recognition fail | Disconnect the host or restrict network access on the device. No individual runtime switch for this grant in stock Android |
| Network state (ACCESS_NETWORK_STATE) | Checks whether a VPN and tailnet address are active to explain how to reach the host | Granted at install, used for Relay connection guidance | Network status hints | Without this information the hint cannot report the active route reliably | No individual runtime switch. Removing the app removes the grant |

The bubble build declares POST_NOTIFICATIONS. Android can show the recording notification in the notification drawer when notifications are allowed. You can also see the active foreground service under Active apps. There is no separate local-network, location, storage or contacts request in their manifests. The keyboard service declares BIND_INPUT_METHOD so only Android can bind it. A package query checks specifically for Tailscale to show connection guidance. Neither adds a user prompt.

## Privacy

With built-in desktop engines, speech recognition and polishing run on your computer. Model downloads and Mac update checks use the internet. If you choose a remote speech engine it receives audio. A remote polishing engine receives text, even if recognition was local. Ask web search sends a search query and fetches result pages. Android Relay sends recordings to the approved computer for processing and returns text. The host’s engine choices apply there too. The direct route can use LAN or a configured tailnet. The cloud development stack also has an account-backed route in debug builds.

## Desktop app-internal permissions

Tauri limits which native commands Munia’s own windows can call. The main window, recording capsule and Ask window have core/window operations (visibility, focus, size, position, decoration, input and monitor controls), shortcut registration, settings storage, clipboard text read/write, startup, process and opener scopes. The Windows main window also has minimise and maximise controls. These declarations grant no macOS or Windows privacy consent. [Exact shared scopes](../apps/desktop/src-tauri/capabilities/default.json) · [Windows scopes](../apps/desktop/src-tauri/capabilities/windows-main.json)
