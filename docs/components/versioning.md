# Vector clocks and version sets

**What it does.** Tracks which writes each version is based on, and keeps every version that no other version replaces.

**How it is used.** `dynamo.versioning`:

- `VectorClock`: entries (`ClockEntryId` → counter) and `order(other)`: equal, older, newer, or concurrent.
- `ObjectVersion`: a clock and a value, with a SHA-256 `digest()`.
- `VersionSet`: the one rule for adding versions, used by reads, writes, and compaction.
- `ClockAdvancer.advance(...)`: the clock of a new version.
- `ContextCodec`: turns a clock into the opaque context text that clients carry.

**Design.** §3 "Updating the vector clock", §4, DU-12, DU-14.

**Two departures from the paper.**

1. *Several entries per node (DU-12).* An entry ID is the node ID, its run number, and an entry number. A coordinator
   continues its own entry only if the context holds its latest counter for the key and it has held the token without a
   break. Otherwise it starts a new entry. A write from an old or empty context therefore becomes a concurrent version
   instead of being dropped after it was acknowledged. `VectorClockRandomTest` checks this on 5,000 random histories,
   and it fails if the paper's one-entry rule is put back.
2. *No size limit (DU-14).* Entries are never dropped, so a merge of any number of versions replaces all of them.

**Settings.** None.

**Known limits.** Clocks grow by one entry after each coordinator restart or out-of-date write. Growth is measured by
`dynamo.clock.entries` and watched by the `VectorClocksLarge` alert.
