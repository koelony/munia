# Keyboard accessibility

Describe the spoken key meanings, compact layout and verification boundaries.

[Plan index](index.md)

Typing keys expose their actions as accessibility labels. Radical keys use a
Cantonese language span for the radical and include the Latin key name.
Candidates announce their rank and the total count with the same positions in
the strip and grid. Shift exposes the current case state. The pinned literal
key uses a polite live region for changes to the composing text.

Portrait rows have a 52 dp touch pitch by default, with 44 dp key faces. Short and
Tall use 48 and 58 dp respectively. Adjacent touch cells share a boundary inside
the visible gap, including at the staggered row edges. Footer actions use 48 dp of horizontal space where they
fit. At 320 dp, the six-key URL footer starts at 46 dp per key before spare
space is distributed. Dense letter and symbol rows divide the width among
their columns, so individual keys in those rows are narrower. Long literal
labels and long custom actions can ellipsize. The accessibility label keeps
the full text. The candidate strip scrolls horizontally.

The key preview uses the platform animation setting and appears without
animation when system animators are disabled. Standard key text, unselected
candidates, selected candidates and the voice shortcut reached at least
5.38:1 calculated contrast in both keyboard themes. The compact emulator
check uses a 320 dp screen and Android font scale 1.3. A physical-device
pass is needed to measure comfort during sustained one-handed use.
[Android accessibility guidance](https://developer.android.com/guide/topics/ui/accessibility/apps)

In landscape, the keyboard surface spans the window. The key grid adds a
common inset on an obstructed side only when that cutout intersects the grid.
Navigation and waterfall insets apply independently. The remaining band below
the keys houses Android's IME navigation controls. The toolbar uses 32 dp so
letter rows can reach about 39–42 dp on the reference emulator. The height
budget includes the optional number row and swipe tip when shown. Five-row
pads can use shorter rows. The expanded candidate grid scrolls within the
height of the key area. Radical labels fit on a single line in landscape.
