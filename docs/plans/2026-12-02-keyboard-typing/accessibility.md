# Keyboard accessibility

Describe the spoken key meanings, compact layout and verification boundaries.

[Plan index](index.md)

Typing keys expose their actions as accessibility labels. Radical keys use a
Cantonese language span for the radical and include the Latin key name.
Candidates announce their rank and the total count with the same positions in
the strip and grid. Shift exposes the current case state. The pinned literal
key uses a polite live region for changes to the composing text.

Keys are 48 dp high. Footer actions use 48 dp of horizontal space where they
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

In landscape, the touch keyboard budgets the toolbar, composition strip and
keys together at about 45% of screen height. The expanded candidate grid
scrolls within the allotted key area. Vertical touch targets are shorter on
these layouts. Tone and radical hints fit on a single line, while accessibility
labels retain their full meaning.
