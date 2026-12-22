# Ring map

**What it does.** Says which nodes hold each token, and maps keys to tokens.

**How it is used.** `dynamo.ring`. `Key.of(bytes)` hashes a key with MD5 to a `RingPosition`. `RingMap.tokenOf(key)` takes
the first log2(Q) bits, and `preferenceList(token)` returns the primary and then the replicas. `doubled()` splits every
token in two without moving data. `checkPublishable(previous, incomplete)` checks the rules in data-model.md before the
gateway publishes a map. Maps are JSON on disk and in messages, and never change after they are made.

**Design.** §2.2, §2.3, §2.5, DU-2.

**Settings.** None directly. N, W, and R are stored in the map.

**Known limits.** The clockwise substitute walk is part of Story 2 and is not built yet.
