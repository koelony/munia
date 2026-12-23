# Measuring words and speed

What is counted, how the typing test is timed, and what is stored. Back to [index](index.md).

## Words

A run of letters or digits is one word. Every Han, kana or Hangul character is a word of its own. An
apostrophe, a hyphen or an accent mark does not end a word. Punctuation and emoji are not words. So
"don't stop" is 2 words and "今晚 6 點 OK" is 5.

Spoken and typed text use the same rule, so the two speeds can be compared.

## Speaking

Munia adds a Dictate or Translate result once it has confirmed that the text is in the field of another
app. The words are those of the text that went in, after polishing or translation. The time is the
length of the recording, with its pauses, minus the parts that could not be transcribed.

Speaking speed is words divided by minutes. It appears after 10 seconds of counted dictation. It is one
number for all dictation, so for someone who dictates in Chinese and in English it is a mix of both.

## The typing test

The person chooses a sentence in English, Traditional Chinese or Simplified Chinese, and types it in
Munia's own field with the keyboard they normally use. Suggestions, autocorrect and swipe typing stay
on, because that is how people type.

The test gets the size and the moment of each change to the field. A change belongs to the time since
the change before it. Two kinds of change add neither characters nor time:

- the first one, because nothing says when the person began it. This also goes for the first one after
  the keyboard picker was open;
- one after a break of more than 10 seconds.

The desktop limit for a break is 2 seconds, because the desktop app sees every key. On Android a Chinese
keyboard can hold back a whole phrase and hand it over in one change, several seconds after the last one.
For the Chinese sentences the limit is therefore 3 seconds for each character of the change, if that is
longer than 10 seconds. Without this, slow typists were told that they had not typed the text.

A new attempt starts when everything is deleted or typed over, which means that less than one sixth of
the text is left, and after a change that adds more than 24 characters, such as a paste.

The result is saved only when the text is close to the sentence (at most 20 % of the letters differ), at
least half of it was typed by hand in this attempt, and the speed is at most 120 English words or 200
Chinese characters a minute. The fastest of 37,000 people in a study of phone typing reached
[85 words a minute](https://www.aalto.fi/en/news/smartphone-typing-speeds-catching-up-with-keyboards).
Otherwise the page says what to do. A new test replaces the last one.

Typing speed is the words typed by hand divided by the counted time. The words come from the known
sentence, so a missed space does not join two words into one.

The test cannot tell voice typing a few words at a time from fast typing. The limit above stops most of
it in English, but slower speech gets through, so the page also asks people not to use it. Android has no
reliable way to switch it off for one field: Gboard 14.2 kept its microphone key with the private options
`nm` and `noMicrophoneKey`.

Turning the phone or switching dark mode during the test starts it again.

## Times faster

Speaking speed divided by typing speed, with one decimal. It appears when speaking is at least 1.05 times
as fast and both speeds are for the same kind of language. Munia knows two kinds: Chinese, Japanese and
Korean, and all others. So French dictation is compared with the English test. Dictation is of the first
kind when at least half of its words are Chinese, Japanese or Korean characters.

## What is stored

One preferences file, `speed_stats`, with six values: words, how many of them are Chinese, Japanese or
Korean characters, speaking time, and the words, time and kind of language of the last typing test.

There is no text, no app name and no time of day. Nothing is sent or logged, and Android's backup is off
for Munia. The totals stay after an update or a restart. **Reset** clears all of them.
