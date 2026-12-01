# Typing settings

Define the app controls that configure the Android keyboard.

[Plan index](index.md)

Settings → Set up your keyboard opens Typing settings. The page uses the app’s
existing native views and BrandUi. It offers four typing layouts, a default
layout, Cangjie generation, Jyutping tolerance and tone hints, associated phrases, learning and
its reset confirmation, and separate sound and vibration switches.

At least one layout stays enabled. First use opens the configured default.
Later fields restore the last enabled layout, falling back to the default when
needed. Tap the globe to cycle enabled layouts and hold it for Android’s
picker. When only one layout is available or the field forces a layout,
the globe opens Android’s picker. Password and numeric fields retain their
manual layouts regardless of the enabled list.

The app distinguishes the requested shape generation from the table each
engine actually uses. A missing or invalid generation 3 index falls back to
generation 5 for that engine. Quick can derive its codes from the selected
Cangjie table or use a matching explicit import. Dictionary lines show the
actual source and entry count, and the generation for imported shape tables.

The IME reloads settings when input starts and when its view is shown. The existing last
layout, lazy-sound and learning preferences retain their keys. Learning
identities retain the existing scope for each unchanged table.
