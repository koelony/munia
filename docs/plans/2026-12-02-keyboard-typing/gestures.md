# Letter gestures

Define how a letter key resolves a touch, exposes its secondary character and
leaves room for a future glide decoder.

[Plan index](index.md)

## Touch decisions

A tap with at most 6 dp of jitter types the letter. A downward stroke
qualifies at 18 dp when horizontal travel is less than both 0.6 times the
downward travel and half the starting key's width. The preview changes from
the letter to the secondary character as soon as the stroke qualifies.
Releasing within the corridor commits that character. A vertical stroke can
continue across a row boundary in the same column. Moving sideways off the
starting key, travelling sideways more than 0.6 key widths, or entering a
different key outside the downward corridor reserves the path for glide.
The reservation lasts until release, even if the finger returns to the
starting column. Flicking up, rejected diagonals and reserved paths produce
no text. Overlapping taps are tracked independently. The latest finger owns
the shared preview.

A 300 ms hold within the jitter tolerance opens the options above the key.
The secondary character appears first and is selected. Selection moves
relative to the finger position when the popup opens. Release to commit
the selected option. TalkBack names the secondary and offers a direct
insertion action as well as the long-click menu. A composing Jyutping key
offers a separate tone action when its secondary doubles as a tone digit.
Space and Backspace keep their own gestures.

The classifier receives samples in dp and tracks the starting cell. A future
glide decoder can take the path when it enters the reserved state and render
its trail. No trail or glide decoding runs in this milestone.

## Secondary characters

| Keys | English and email | Chinese layouts |
| --- | --- | --- |
| q w e r t y u i o p | 1 2 3 4 5 6 7 8 9 0 | 1 2 3 4 5 6 7 8 9 0 |
| a s d f g h j k l | @ # $ _ & - + ( ) | ， ？ ！ ： ； 、 「 」 。 |
| z x c v b n m | * " ' : ; ! ? | 『 』 （ ） … — ～ |

URL fields keep the top-row digits and put `/ . - _ :` on a through g.
The password map uses the English ASCII characters and no accented options.
Numeric editors keep their existing numeric pad. Flicks and number-row taps
use the ordinary punctuation boundary rule, which commits the best full
Chinese candidate or the raw code before the requested character. Holding a
Jyutping tone digit while composing can still enter the tone, and shape
wildcards remain long-press options when enabled.

Show key hints is on by default and draws the secondary in a muted upper
corner. The separate Jyutping tone preference marks digits that double as
tones. The optional Number row provides a short row above the letters.
The bilingual tip appears on the first three eligible keyboard openings until
dismissed and yields to the candidates. Password, private and incognito
editors skip it.
