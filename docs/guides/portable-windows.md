# Portable Munia on Windows

The portable ZIP runs without installing. Munia keeps its files in the `userdata` folder next to
`munia.exe`, so you can move or back up the whole `Munia` folder:

```
Munia\
  munia.exe
  munia-portable.txt    marks this copy as portable; keep it
  userdata\
    data\               settings, dictionary, models, language presets, run timings
    Logs\               munia.log
    WebView2\           the browser profile behind Munia's windows
```

Extract the whole ZIP to a folder where you can save files, such as Documents or a USB drive. Don't
use Program Files or a network folder. If Munia can't write to `userdata`, it says so and closes.

The copy from the [installer](../../README.md#download) keeps its files in `%APPDATA%` and
`%LOCALAPPDATA%`.

## Update

1. Quit Munia from its icon in the notification area.
2. Extract the new ZIP to the same place and replace the files. The ZIP has no `userdata` folder,
   so your data stays.

If you extract it somewhere else, move `userdata` into the new `Munia` folder.

## If you used an earlier portable version

Versions up to 1.4.1 kept everything in AppData, in the same place as an installed copy. The first
time the new version starts, it asks whether to copy those settings and models:

- **Yes** copies them to `userdata`. Models can take several gigabytes and a few minutes.
- **No** starts with new settings.
- **Cancel** closes Munia and asks again next time.

The originals are never changed or deleted. If the copy is cancelled or interrupted, Munia removes
the unfinished part and asks again. Built-in web search isn't copied; set it up again in
**Settings → Search**.

Once everything works, and only if you don't also use an installed copy, you can delete
`%APPDATA%\dev.koelony.munia` and `%LOCALAPPDATA%\dev.koelony.munia` to free the space.

An installed and a portable copy can be on the same device, each with its own settings. Only one
runs at a time: starting the second shows the first.

## What doesn't move with the folder

Windows keeps these on each device:

- **API keys and your Koelony Cloud sign-in** are in Windows Credential Manager. Enter them again on
  another device. An installed and a portable copy on the same device share them.
- **Launch at login** is a Windows setting for each device. Turn it on where you want it.
- **Microphone access and firewall choices.**

Built-in web search has to be set up again after the folder moves or its drive letter changes.

Each device also needs the Microsoft Edge WebView2 Runtime and the x64 Visual C++ runtime. Windows
and graphics drivers can keep small records of their own, such as shader caches.

`userdata` can hold the keys that identify your copy to paired devices. Treat the folder as private,
and don't use two copies of it at the same time.
