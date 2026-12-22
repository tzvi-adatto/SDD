# Storage engine

**What it does.** Stores one node's data: a sorted in-memory map (memtable) that is written to sorted files on disk, which
are merged in the background.

**How it is used.** `StorageEngine.open(folder, memtableBytes, compactionFiles, listener)` in `dynamo.storage`, then
`put(key, versions)`, `get(key)`, and `scan(token, q)`. A full memtable is written to disk by a background thread while a
new one takes writes. `Compactor` merges 4 files of similar size (within 2×) into one, using `VersionSet`, so concurrent
versions are always kept. Each file block has a CRC32C checksum that is checked on every read. `FileList` names the files
in use and is replaced in one step, so a crash never leaves a mix of old and new files. Files it does not name are deleted
at startup.

**Design.** §2.4 "Local storage engine", "Flushing", and "Compaction"; §7 "Disk or data corruption".

**Settings.** `storage.memtable.bytes`, `storage.compaction.files`.

**Known limits.**

- **No write-ahead log, by design.** Writes still in the memtable are lost if the node crashes. With W = 1 that can lose an
  acknowledged write. This is an accepted risk (design §12).
- A damaged block raises `CorruptDataException` and is never returned. Copying the data again from other nodes is Story 2.
- Compaction is not yet slowed down when reads get slow (Story 2, background work limit).
- If the disk falls behind by 4 full memtables, writes wait for it.
