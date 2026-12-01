# Associated phrases and code lookup

Describe the offline choices available during and after Chinese candidate selection.

[Plan index](index.md)

After an explicit candidate commit empties the composition, the strip can offer
suffixes that complete Chinese phrases from the development seed. For example,
selecting 唔 can offer 該, 係 or 好. The index groups phrases by their proper Han
prefixes and orders them by seed weight. Tapping a suffix appends only that
suffix, and the completed phrase can serve as context for another suggestion.
Longer known context takes precedence over shorter context.

Associated phrases are enabled by default and can be disabled in Typing
settings. Any typing key, cursor move or editor switch dismisses the choices.
Before a selection, the IME checks that the original editor still owns the
cursor and the committed text immediately before it. Opt-in learning can
reorder these seed phrases through the same field policy and bounded counts
as ordinary candidates, scoped to the seed and separate from candidate counts.

Hold a candidate in the strip or grid to open 查碼. It shows exact Jyutping
readings, generation 5 Cangjie codes, and the current Quick table’s codes.
Shape codes show the radicals and Latin letters. If a loaded table has
no exact entry, its line says “Not in table.” The lookup stays offline and
does not write or log candidate text.
