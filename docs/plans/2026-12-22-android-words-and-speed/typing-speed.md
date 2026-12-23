# Typing speed: why a test

What counting in other apps would give on Android, and why Munia uses a test instead. Back to
[index](index.md).

## What was measured

Android tells an accessibility service when the text of a field changes, and how many characters were
added and removed. The floating bubble's service already receives these events.

A small test app logged the events while a script tapped the on-screen keyboard at known times. The
table compares the speed from the events with the real one, from the touches and the characters that
reached the field. This ran on an Android 15 emulator with Gboard, not on a phone.

The table has 43 runs. Left out are 15 that were repeated, because the emulator stalled, the test service
had stopped or the wrong field had the focus, and 4 first tries.

- **Desktop rule:** a gap of more than 2 seconds is a pause.
- **Phone rule:** a gap of more than 10 seconds is a pause. A change of more than 20 characters and an
  emptied field are skipped.

| Typed | Runs | Desktop rule | Phone rule |
| --- | --- | --- | --- |
| English, letter by letter | 3 | -0.9 to -1.5 % | the same |
| English, suggestions and autocorrect | 8 | -1.2 to -2.3 % | the same |
| English, in a web page or a Compose field | 7 | -1.4 to -1.8 % | the same |
| English, swipe typing | 3 | +6.2, -3.2, -3.7 % | +6.2, -3.2, -2.8 % |
| English, sending a message empties the field | 5 | -1.4, -1.4, +7.2 %, twice nothing usable | -1.5 to +7.5 % |
| English, the app puts text in the field | 2 | -1.4, +10.2 % | the same |
| English, with pasted text | 3 | -9.5, +10.2, +17.9 % | -2.8, +14.7, +16.4 % |
| Chinese, Quick | 3 | -4.6, -2.1, +18.3 % | -4.6, -2.1, -3.0 % |
| Chinese, Pinyin, word by word | 3 | +27.1 %, twice nothing counted | -0.1 to +0.4 % |
| Chinese, Pinyin, phrase by phrase | 3 | nothing counted | -2.5 to +2.8 % |
| Chinese, Zhuyin, phrase by phrase | 3 | nothing counted | -3.6 to +2.4 % |

The desktop rule does not work for Chinese. Gboard keeps the letters to itself until a word or phrase is
chosen, so the field changes once every few seconds.

The phone rule was within 5 % in all 12 Chinese runs. The limit was chosen with these runs at hand, so it
needs a check on new data before anyone relies on it.

## Why not count in other apps

Counting is possible, but a test is the better start:

- **Consent.** It is a new use of the Accessibility service. People would have to agree to it, and
  [Google Play](https://support.google.com/googleplay/android-developer/answer/10964491) wants its form
  sent again when an app changes how it uses the service.
- **Reach.** Only people who turned on the floating bubble would get a typing speed.
- **Trust.** The events do not say how text was made, so voice typing in another keyboard looks like
  typing. Android 17 tells which changes come from a keyboard, but not whether they were typed or spoken.
  This follows from the documentation and was not tested.
- **Errors nobody can see.** A paste, a sent message or a change by the app moved the result by up to
  18 %, and there is no known sentence to check it against.

## How close the test is

The same script typed the sentence in Munia itself, on the same emulator:

| Typed | Real speed | Munia measured | Error |
| --- | --- | --- | --- |
| English, letter by letter | 39.5 words a minute | 39.5 | 0.0 % |
| English, letter by letter | 60.0 words a minute | 60.0 | 0.0 % |
| Chinese, Pinyin | 49.8 characters a minute | 48.2 | -3.1 % |
| Chinese, Pinyin | 36.2 characters a minute | 34.5 | -4.5 % |

Eight earlier runs, before the last changes to the test, were 0.0 to 4.5 % off. In one more run the
keyboard closed before the typing began, and Munia stored nothing.

## If counting is added later

- Off until the person agrees, with an off switch, and with the Google Play form sent first.
- Sizes and times only, never the text.
- Skip password fields by checking the field itself. Their sizes arrive like any others (2 runs, -1.5 %).
- Keep `notificationTimeout` at 0. With 100 ms Android dropped events and the speed was 21 % too high
  (1 run).
- Keep `canRetrieveWindowContent` on. Without it, a web page sent no events in 3 of 4 runs. The fourth,
  after a service with it had been on, is in the table.
