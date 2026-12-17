# Data Model: Dynamo-Style Distributed Key-Value Store

**Plan**: [plan.md](./plan.md) | **Design**: `design_spec.md`

Tags such as (DU-1) refer to approved
[design updates](./research.md#design-updates).

## Versions

### VectorClock (design §3, §4)

A list of entries. A node can have several, because it sometimes has to start a new one.

| Field | Type | Rule |
|-------|------|------|
| `entryId` | Node UUID, run number, entry number | Names the node that created the entry. Never reused (DU-12) |
| `counter` | 64-bit integer | Starts at 1 and goes up by 1 each time the entry is continued |

Comparing clocks A and B, where a missing entry counts as 0:

| Result | Condition |
|--------|-----------|
| Equal | Every counter is the same |
| A is older | Every counter in A is at most the one in B, and at least one is lower |
| Concurrent | Each has a counter higher than the other's |

**Incrementing** (DU-12): the coordinator handles one write per key at a time. It copies the context's clock, then:

1. It looks for an entry in the context that it may continue. All of these must be true:
    - It created the entry in its current run.
    - It is in the token's preference list, and since it created the entry it has not given up the token or dropped
      damaged data for it.
    - The counter in the context equals the highest counter for that entry in the versions it stores for the key.
2. If it finds one, it adds 1 to the counter. If it finds several, it uses the one with the highest entry number.
3. Otherwise it adds a new entry with counter 1.

Entries are never dropped (DU-14). An entry takes about 40 bytes.

### ObjectVersion

| Field | Type | Rule |
|-------|------|------|
| `clock` | VectorClock | Never empty |
| `value` | Bytes | 0 to 1 MB |
| `digest` | SHA-256 | Fingerprint of the clock's counters and the value |

Versions never change after they are created.

### VersionSet

All versions of one key that no other version replaces. Adding version V:

1. If V is older than a version in the set, ignore it.
2. If V has the same clock as a version in the set, it is the same version. Ignore it.
3. Otherwise remove every version older than V and add V.

Adding the same versions in any order gives the same set. Reads, writes, repair, transfer, and compaction all
use this one rule.

### Context

Opaque to clients. It holds a format number and one clock that takes the highest counter for each entry across
all versions returned. An empty context means "new key". If the key already exists, the write is kept as a
concurrent version. An unreadable context is rejected as invalid.

## Placement

### Ring position and token

- **Position**: the 128-bit MD5 hash of the key.
- **Token**: an index from 0 to Q−1, taken from the first log2(Q) bits of the position. Q is a power of two and
  at least 16. When Q doubles, token `t` becomes `2t` and `2t + 1`.

### RingMap (design §2.5)

| Field | Type | Rule |
|-------|------|------|
| `clusterId` | UUID | Created once; maps from another cluster are rejected |
| `version` | 64-bit integer | Goes up by 1 with each change |
| `n`, `w`, `r` | Integers | 1 ≤ W ≤ N and 1 ≤ R ≤ N |
| `tokens` | List of Q assignments | Each has one primary and an ordered list of replicas |
| `members` | List of Node | Every assigned node is a member |

**Rules checked before publishing**: no node appears twice for a token; each token has the smaller of N and the
node count in copies, except for copies that are being rebuilt after a removal or whose transfer is postponed (DU-18); one join adds at most one new
holder to any token (DU-2).

### Node

| Field | Type | Rule |
|-------|------|------|
| `nodeId` | UUID | Created on first start and saved to disk |
| `runNumber` | 64-bit integer | Goes up by 1 on every start and is saved to disk before the node accepts writes. Used in clock entry IDs; not part of the ring map |
| `address` | Host and port | May change when the node restarts |
| `failureDomain` | Text | Optional |

**Membership states** (held by the gateway):

```text
(unknown) → JOINING → MEMBER → LEAVING → REMOVED     live removal
                        └────────────────→ REMOVED     removal of a lost node
```

A restart does not change the state. A removed node that returns gets a new ID and starts again at JOINING.

### MembershipChange

`time`, `type` (join, leave, removal of a lost node, address change, repair), `nodeId` (empty for a repair), `token`
(repairs only), `ringVersion`, and `requestedBy` (node or console). Entries are only ever added.

### TokenTransfer (design §2.5)

`token`, `role` (primary or replica), `from`, `to`, `attempt`, and `state`:

```text
PENDING → STREAMING → COPIED → PUBLISHED → FINAL_SYNC → DONE
              └→ RETRY (same source once, then each other holder) → STREAMING
              └→ POSTPONED (no holder answered; assignment unchanged) → PENDING
```

The old holder deletes its data only on entering DONE (DU-3), and only if it has no role for the token in the new ring
map (DU-15). A POSTPONED transfer returns to PENDING after 60 seconds.

## Node state

### Storage files (design §2.4)

| Item | Contents |
|------|----------|
| Memtable | Sorted map from (position, key) to VersionSet; a new one starts at 64 MB |
| Sorted file | Data blocks, each with a CRC32C checksum, then an index, a Bloom filter, and a footer; never modified |
| File list | Names of the files in use; replaced in one step after each flush or compaction |

Files not in the file list are leftovers from a crash and are deleted at startup.

### Hint (design §7)

`targetNodeId`, `key`, and `version` (one ObjectVersion). Hints are kept in a separate engine per target. A hint is deleted after
the target confirms it. If the target has been removed, hints go to the token's current primary.

### PeerHealth (design §7)

Held by each node, and by the load balancer, for each peer:

```text
UP ──(3 missed replies in a row)──→ DOWN ──(a ping is answered)──→ UP
```

Any reply resets the missed count. A down peer is pinged every second.

### MerkleTree (design §7)

One per token while a comparison runs. It has 1,024 leaves, each the SHA-256 of the sorted keys and version
digests in that part of the token. Each parent is the hash of its two children.
