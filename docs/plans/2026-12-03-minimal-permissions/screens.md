# Permission choices and interface copy

These are proposed layouts and strings for first run, everyday use and changing access later. [Plan index](index.md)

## Welcome and practice

Default the choice to Basic. Ask for the microphone when the user starts the sound check. A user can explore settings without recording. Keep the existing speech, language and AI choices, explain where processing happens, then offer an exercise matched to the chosen output method.

~~~
How would you like to dictate?
(•) Basic — microphone only       [Shortcut + Copy]
( ) Full — choose features        [Fn, typing, context]
                                      [Continue]

Test your microphone
Speak when the meter appears.     [Test microphone] [Skip]
Speech engine: Built-in           [Choose engine]
Polishing: Built-in               [Change]

Try dictation
[Record]  or press your shortcut        [Stop] [Cancel]
Your result: …                          [Copy]
Paste here with ⌘V: [                                ]
~~~

Welcome: “Basic uses a normal shortcut. Copy the result and paste it yourself.” / 「基本模式用一般快捷鍵錄音。完成後撳『複製』，再自己貼上。」 Full: “Choose what Munia can do in other apps.” / 「揀 Munia 可以喺其他 app 做啲咩。」 Name the active endpoint on the engine screen before recording. For a remote polish preset, say that text goes there even when speech recognition is local.

## Full feature selection and permission request

~~~
Choose features                          Access needed
[ ] Use Fn to record                     Accessibility
[ ] Type the result                      Accessibility
[ ] Paste the result automatically       Accessibility + System Events
[ ] Use selected text / cursor context   Accessibility
[ ] Adapt style to app and window        System Events
[ ] Recognise sites in Safari            Safari Automation
                                      [Continue with current features]

Enable automatic paste?
Munia will press ⌘V in the app where you started.
Accessibility       Allowed
System Events       Needs permission
[Allow System Events]  [Keep manual paste]
~~~

Offer only compatible output choices (manual, type or paste). Show the selection-copy fallback separately before enabling it if it would need System Events. Cursor and selection reads warrant their own feature opt-ins even where they share a system grant. Name the browser in the action. When an earlier grant is denied, replace Allow with Open Settings. After a partial grant, show which step is missing and keep manual paste available.

| Moment | English | 香港粵語 |
|---|---|---|
| First mic test | “Allow Microphone to test your voice and record when you start dictation.” | 「允許使用咪高峰，就可以試音，同埋喺你開始聽寫時收音。」 |
| Fn | “Allow Accessibility to start and stop recording with Fn while another app is open.” | 「想喺其他 app 用 Fn 開始同停止錄音，就要開『輔助使用』。」 |
| Automatic typing | “Allow Accessibility so Munia can type the result into your current field.” | 「開啟『輔助使用』，Munia 就可以將結果打入你用緊嘅文字欄。」 |
| Automatic paste | “Allow Accessibility and control of System Events so Munia can press ⌘V for you.” | 「允許『輔助使用』同控制 System Events，Munia 就可以代你撳 ⌘V。」 |
| Selection / cursor | “Allow Accessibility to read the selected text or the words before your cursor for this feature.” | 「呢個功能要用『輔助使用』讀取你揀咗嘅文字，或者游標前面嘅文字。」 |
| Copy fallback | “If the app cannot provide a selection directly, allow Munia to press ⌘C using System Events.” | 「如果個 app 畀唔到你揀咗嘅文字，可以允許 Munia 透過 System Events 代撳 ⌘C。」 |
| App and window | “Allow control of System Events to recognise the app and window and adapt your writing style.” | 「允許控制 System Events，Munia 就可以按你用緊嘅 app 同視窗調整語氣。」 |
| Browser | “Allow control of Safari to recognise the site from the active tab’s address.” | 「允許控制 Safari，Munia 就可以用目前分頁嘅網址辨認網站。」 |
| Clipboard restoration | “To put your clipboard back after automatic paste, Munia reads its previous contents.” | 「自動貼上之後想還原剪貼簿，Munia 就要先讀取原本嘅內容。」 |
| Denied | “Manual paste is ready. You can enable automatic paste later in Settings.” | 「你可以自己貼上。之後想自動貼上，可以去設定開返。」 |

## Daily use and settings

~~~
Recording … [Stop] [Cancel]       →      Result ready [Copy]
Copied. Paste with ⌘V.                   [Dismiss]

Settings / Permissions
Mode: Basic                              [Change]
Microphone                     Allowed   [System Settings]
Shortcut: Control + Option + D           [Change]
Output: Copy, then paste manually
Advanced features                        [Choose features]
Launch at login                   Off    [Toggle]
~~~

The chord is illustrative. Bind it only if available. “Copied. Paste with ⌘V.” / 「複製咗，撳 ⌘V 就可以貼上。」 Announce copy success only after the write succeeds. In Full, reuse the feature list and label each effective state “On”, “Off” or “Needs permission”. In Basic, suppress notices about disabled advanced features. Changing a feature in Settings opens the same explanation and system request as first run. A link to the appropriate OS pane lets users revoke a grant. A switch disables Munia’s use of it.

## Windows and Android

~~~
Windows / Voice setup
Microphone for desktop apps       [Test] [Open Windows Settings]
Output      (•) Manual paste   ( ) Type into current app
Start with Windows                [Off]

Android / Try Munia
[Practise here]    [Enable keyboard]    [Choose keyboard]
Relay devices      [Scan a QR code]     [Manual pairing]
~~~

| Feature | English | 香港粵語 |
|---|---|---|
| Windows microphone | “Allow desktop apps to use your microphone in Windows Settings. This switch also affects other desktop apps.” | 「喺 Windows 設定允許桌面應用程式使用咪高峰。呢個開關亦會影響其他桌面 app。」 |
| Login item | “Start Munia when you sign in. You can also open it yourself.” | 「登入時自動開 Munia。你亦可以自己開。」 |
| Provider key | “Save this service key in your system credential store.” | 「將呢個服務嘅密鑰儲存喺系統嘅認證儲存區。」 |
| LAN / remote service | “Connect to the server you selected. A speech server receives audio. A polishing server receives text.” | 「連去你揀嘅伺服器。語音伺服器會收到錄音，執字伺服器會收到文字。」 |
| Android microphone | “Allow Microphone to record this take.” | 「允許用咪高峰錄低今次講嘅內容。」 |
| Keyboard | “Enable Munia Keyboard to dictate in other apps. You can try recording here first.” | 「啟用 Munia 鍵盤就可以喺其他 app 聽寫。你可以先喺呢度試錄。」 |
| Camera | “Use the camera to scan your computer’s pairing code, or enter compatible pairing details manually.” | 「用相機掃描電腦嘅配對碼，或者手動輸入相容嘅配對資料。」 |
| Network status | “Munia checks the network connection to show how to reach your paired computer.” | 「Munia 會檢查網絡連線，提示你點樣連返已配對嘅電腦。」 |

Windows should surface the existing mic status and settings action only when needed. Retain portable startup opt-in. On Android, preserve the current on-use mic and camera requests and practise-without-keyboard path. Offer manual pairing beside scanning, keep the model download and Relay destination explicit, and avoid adding notifications for foreground recording.
