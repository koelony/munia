# Dictionary data

Define development coverage, the import boundary and sources pending approval.

[Plan index](index.md)

## Development lexicon

Each engine has a small hand-written, checked-in development seed. It covers
common Hong Kong characters and short words, homophones or shared codes,
missing matches and a few alternative forms. Seed metadata labels its scope,
scheme and, for shape input, table generation. The seed supports development
and deterministic tests. Broad typing coverage requires a separate data decision.

Jyutping’s bundled development seed has 600 characters and 159 words and
phrases. Lookup preserves case for literal commits and matches tone-marked or
toneless syllables. A bounded search combines character matches across valid
syllable splits. Complete dictionary choices lead, followed by initial
abbreviations such as `ngd` for 我哋 and then partial choices and optional lazy
matches. Combinations of individual characters appear below dictionary
entries only when a dictionary phrase does not cover the input. Partial
choices can consume a prefix. The optional `n/l` and `ng`/zero-initial rules
preserve explicit tones and default off.

The same engine contract handles Cangjie’s full radical codes and Quick’s
first and last radical codes. Single-radical characters retain their code.
The 452-character lab seed uses generation 5. The importer tags shape tables with generation 3 or 5. Typing settings select
the generation, and a missing generation 3 table falls back to generation 5. Optional wildcard matching treats `*`
as one radical and defaults off.
An explicit Quick table can supply its own base ordering, independent of the
ordering in the corresponding Cangjie table.

## Offline import boundary

A dev/build-time importer accepts an explicitly supplied UTF-8 file such as a
Rime `.dict.yaml` or a normalized tabular code list. It validates the expected
columns, scheme, code alphabet, version and weights, and reports malformed rows
with file and line. Imported dictionaries named in a source header must be
explicitly supplied as local inputs. Relative Rime weights require a local
preset vocabulary. An unresolved percentage stops the import with a
file and line diagnostic. It normalizes lookup codes while preserving
the original Unicode output, deduplicates equivalent records and writes a
deterministic compact index of codes, choices and base rank with a versioned
header. Generated artifacts live in a gitignored output path. Normal builds
can use the seed without provisioning downloaded data or a Rime runtime.
Conversion and use are offline. The Android build packages the local index
when present and falls back to the development seed if an index is absent or
invalid, including malformed UTF-8. The on-disk
`MJL1` version stores tone-marked syllables, text and base weights in a
deterministic UTF-8 binary index. Shape indices use `MCL1` with explicit
scheme and generation bytes. The importer tests use original synthetic
inputs.

## Candidate sources

All entries are pending explicit approval. Before approving an import or
distribution, review the exact files and upstream provenance, record their
revision and digest, and retain applicable attribution and notices. A compiled
index inherits the review requirements of its inputs.

| Candidate | Declared licence and scope |
| --- | --- |
| Rime Cantonese | CC BY 4.0 for the main project, including the proposed Jyutping character and word dictionaries, subject to file-level review. The separate map data is ODbL 1.0 and outside the proposed import. [Upstream licence statement](https://github.com/rime/rime-cantonese#readme) |
| Rime Cangjie and Quick | Both repositories declare LGPL-3.0. For generation 5, review the Cangjie base table and any Quick supplement independently. Rime Quick uses the Cangjie base table to build its dictionary. [Cangjie](https://github.com/rime/rime-cangjie#readme) · [Quick](https://github.com/rime/rime-quick#readme) |
| Jackchows/Cangjie5 | Repository declares MIT. Its README identifies an earlier table as the basis, so the exact upstream material and applicable terms require review. [Project and provenance](https://github.com/Jackchows/Cangjie5#readme) |
| Arthurmcarthur/Cangjie3-Plus | Repository declares MIT for its generation 3 project. Its documented source table and the exact files require the same provenance review. [Project and provenance](https://github.com/Arthurmcarthur/Cangjie3-Plus#readme) |
