# Words and speed on Android

Home on Android shows how many words a person has dictated with Munia, how fast they speak, how fast
they type, and how much faster speaking is. The desktop app shows the same in Insights (plan
[typing-speed-and-nudge](../2026-09-26-typing-speed-and-nudge/index.md)). Munia's Android keyboard is
voice only, so people type with another keyboard. Their typing speed therefore comes from a short test
inside the app.

![The card on Home with example numbers: nothing dictated yet, English, dark mode, Cantonese and large text](home-card.png)

![The typing test: before typing, with a Chinese sentence typed, and the result of an English test](typing-test.png)

Status: released in 0.1.1. **Changed 2027-01-01:** Munia can't measure typing in other apps, and few people
want to take a test, so the typing test and the comparison were removed. Home now shows only the words dictated
and the speaking speed, below What's new, the bubble and the voice input practice. The parts below about typing
speed describe the earlier version.

## Goals and non-goals

Goals:

- Count the words and the speaking time of everything dictated into other apps: with the keyboard and
  the floating bubble, through Koelony Cloud and through a paired computer.
- Show a typing speed that people can trust, without a new permission.
- Keep totals only, and only on the device.

Non-goals:

- Counting what people type in other apps. [Typing speed](typing-speed.md) has the measurements and
  the reasons.
- Adding up several devices, or changing the weekly Cloud usage on the Account page.
- The typing nudge of the desktop app.

## Key decisions

- **A typing test in the app, not counting in other apps.** It needs no permission, works without the
  floating bubble, and the text is known, so a wrong result can be refused.
- **Each Chinese character is one word.** Koelony Cloud counts this way, so the number fits the weekly
  allowance. The desktop app does the same outside macOS. On macOS it groups characters into words, so
  its numbers for Chinese are lower.
- **Only text that arrived counts.** Munia already checks whether the text is in the field. Cancelled,
  failed, empty and copied results add nothing, and neither does practice in Munia itself.
- **A part that failed adds no speaking time.** It has no words, so its time would make people look
  slower than they are.
- **Chinese and English speeds are not compared.** A character and an English word are not the same
  amount of text. The card says so instead of showing "times faster".
- **No number is ever estimated.** Speaking speed needs 10 seconds of dictation, as on desktop, and
  typing speed needs a finished test. Until then the card says what is missing.
- **No card in builds without Cloud integration.** They have no voice input, so there is nothing to
  count.

## Parts

| File | Covers |
| --- | --- |
| [Measuring](measuring.md) | What is counted, how the test is timed, what is stored |
| [Typing speed](typing-speed.md) | What counting in other apps would give, and why Munia uses a test |

## Open questions

- The measurements come from an emulator. They should be repeated on a phone, with the keyboards
  people really use for Chinese.
