# Amazon Dynamo: Design Spec (Draft)

Ari & Tzvi · Draft of 2026-12-03

> Built from our Dynamo presentation slides. Items marked **To fill** are open. Notes in *italics* flag spots where the slides may need checking against the paper.

---

## 1. Overview and scope

Dynamo is a highly available, eventually consistent key-value store. Write availability comes before strong consistency: a write should succeed even during node failures or network partitions.

Client API:

- `get(key)` returns one or more versions of the object, plus a **context**. It takes an optional **R** for critical reads (§5).
- `put(key, context, object)` writes a new version. The context identifies the version being updated and carries its vector clock.

**To fill:**

- Goals
- Non-goals
- Target scale (number of nodes, keys, request rate)
- Data model limits (key and value size)

---

## 2. Architecture

### 2.1 Cluster

- A cluster is a set of storage nodes (hosts).
- Each client application runs its own Dynamo cluster, separate from other applications.

### 2.2 Partitioning

- Keys are placed on a consistent-hash ring.
- Through virtual nodes, each physical node owns several unique, non-contiguous ranges of the keyspace.
- A node owns the keys between its predecessor and itself, going counterclockwise. Example: node B owns keys in (A, B].

### 2.3 Replication

- Replication is **per token**, not per node. Each token has a **primary** (the node that owns it) and N−1 **replica** nodes. Together these N nodes are the token's **preference list**. Every key in the token is stored on all of them.
- N is configurable per instance.
- **This departs from the paper.** In the paper, a key's replicas are the next N−1 distinct nodes clockwise on the ring, so moving a token also changes the replicas of its neighbors. Here, the gateway assigns each token's replicas explicitly and records them in the ring map (§2.5).
- **Replica sets never change because of a donation.** When a primary donates a token to a new node, only the primary changes. The token's replicas stay the same, so no replica data moves. Replica sets change only when:
    - the total number of tokens (Q) doubles (§2.5),
    - the cluster still has fewer than N nodes and a new node joins, or
    - a node is permanently removed.

**Choosing replicas (gateway logic):**

- **One role per node per token.** A node is never both the primary and a replica of the same token, so every token has N distinct copies. When a new node steals tokens (§2.5), the gateway only picks tokens the node does not already replicate.
- **Least-loaded first.** When the gateway assigns a replica, it picks the node holding the fewest replica assignments, breaking ties at random.
- **Fewer than N nodes.** While the cluster has fewer than N nodes, tokens have as many replicas as the cluster allows. The gateway adds the missing replicas as nodes join.
- **When Q doubles:**
    1. Each token splits in half. Both halves keep the parent's primary and replicas, so no data moves at the split.
    2. The gateway then rebalances replicas. It moves replica assignments from the nodes holding the most replicas to the nodes holding the fewest, usually the newest nodes. It stops when every node holds about Q × (N−1) ÷ (number of nodes) replicas.
    3. For each moved replica, the new replica copies the token's data from the primary. The old replica deletes its copy only after the gateway publishes the new ring version, the same rule donors follow (§2.5).
- **Tradeoff:** a node that joins without causing a doubling becomes a primary for its stolen tokens but holds no replicas until the next doubling. Since Q doubles each time the node count passes a power of two, this imbalance lasts until the cluster's size next doubles.

### 2.4 Request routing

**Server-driven (load balancer).** The load balancer sends the request to an arbitrary node G. This choice does not use the key's hash. G hashes the key to find the preference list.

- Read: G coordinates the read itself.
- Write: G hands the write to the token's **primary** (e.g., B) to coordinate. If the primary is down, G hands it to one of the token's replicas (C or D) instead. Using one coordinator whenever possible creates fewer conflicting versions.

This is the only routing option. Clients never see the ring map and never contact nodes directly.

**Transport:**

- **Client → load balancer: HTTP.** External clients send `get` and `put` requests over HTTP to the load balancer. The load balancer is separate from the gateway (§2.5).
- **Load balancer → node, and node → node: TCP.** The load balancer forwards each request to a node over TCP. Nodes also use TCP to talk to each other: forwarding writes, replica reads, hinted handoff, and anti-entropy.

**Local storage engine.** Each node stores its data in a memtable that is flushed to disk:

1. Writes go into an in-memory sorted map (the **memtable**).
2. When the memtable reaches a size threshold, the node writes it to disk as a sorted, immutable file and starts a new, empty memtable.
3. A read checks the memtable first, then the files on disk from newest to oldest.
4. Sorted files make it cheap to scan a token range. Donor streaming (§2.5), hinted handoff, and anti-entropy (§7) all scan by range.

There is **no write-ahead log**. Writes still in the memtable are lost if the node crashes. We rely on replication for durability: a crashed node recovers its range from the other replicas through anti-entropy.

This puts the risk on the choice of W. With W = 1, a write can be acknowledged while it exists only in one node's memtable. If that node crashes before the write reaches the other replicas, the write is lost. Anyone who sets W = 1 accepts that risk (see §12).

**Flushing (default).** A node flushes its memtable when it reaches **64 MB**. A new, empty memtable takes writes while the old one is being written to disk, so writes do not wait on the flush.

**Compaction (default).** Compaction is **size-tiered**, and it runs in the background without blocking reads or writes:

- Files on disk are grouped by size. When **4 files** of similar size (within 2× of each other) exist, they are merged into one larger file.
- During a merge, a version is dropped only if another version of the same key is causally newer by vector clock. Concurrent versions are all kept, so the read path can still return them for reconciliation (§4).
- Merging keeps the number of files a read must check small. It also reclaims space from overwritten versions.

### 2.5 Membership and token assignment (gateway)

**Our position: a central gateway decides token ownership.** This departs from the paper, which uses gossip and seed nodes (§4.8–4.9 of the paper). We keep the paper's decentralized design for reads and writes, and centralize only membership.

**Gateway responsibilities:**

- Keeps the authoritative **ring map**: which node is the primary for each token, and which nodes are its replicas (§2.3). The map has a **version number** that goes up by one on every change.
- Accepts node registrations and assigns them tokens.
- Tells affected nodes directly when their tokens are reassigned, and sends the new ring map to every node.
- Is **not** on the read/write path. Nodes route requests using their own cached copy of the ring map.

**Startup:**

1. Start the gateway first. It begins with an empty ring map.
2. Start storage nodes independently, each running in its own thread. Each node is configured with the gateway's address.
3. On startup, each node registers with the gateway ("I exist, here is my address").
4. The gateway assigns the node tokens and replies with the node's tokens and the current ring map.

**Adding a node later (manually created):**

1. The new node starts and registers with the gateway, the same way as at startup.
2. The gateway picks tokens for it **at random** from the existing nodes (see "Token scheme" below). Each node that gives up tokens is a **donor**.
3. The gateway contacts each donor **directly** (no gossip): "tokens X, Y are now owned by the new node."
4. Each donor streams the data for those tokens to the new node, then confirms to the gateway.
5. Once all donors confirm, the gateway increments the ring version and pushes the new ring map to all nodes.
6. Donors delete the data for the tokens they gave away only after the new ring version is published.

**If a donor fails before it finishes donating:**

1. The gateway asks the donor **once more**.
2. If that fails too, the gateway asks a **backup**: one of the token's replicas, which holds the same data (§2.3). The backup streams the token's data to the new node and confirms to the gateway.
3. If that backup also fails, the gateway tries the token's other replicas in turn.
4. If no node holding the token responds, the token stays with its current primary, and the gateway retries the transfer later. The new node still joins with its other tokens.
5. A failed donor that comes back learns that it is no longer the primary when it next receives a newer ring map. Before deleting anything, it syncs the token with the new primary using Merkle trees (§7), because it may hold writes that no other node has. It deletes its copy only after the sync finishes.

Startup and adding a node use the same algorithm. The first node to register gets every token, and each later node takes a share from the existing nodes.

**Token scheme (gateway logic):**

- The ring is divided into **Q equal-sized tokens**. The gateway starts with Q = 16, so the first node owns all 16.
- Each node should own at least **16 tokens**. When a new node joins, the gateway checks whether Q ÷ (number of nodes) is still at least 16.
- If it is not, the gateway **doubles Q** by splitting every token in half. A split does not move any data: both halves stay with the node that owned the original token. The gateway increments the ring version and publishes the new map.
- The gateway does **not** reshuffle the whole ring. The new node **steals** about Q ÷ (number of nodes) tokens, picked at random from all tokens owned by existing nodes. Only the stolen tokens move, through the donor process above. Every other token stays where it is.
- Because the picks are random, nodes end up with roughly equal shares, not exactly equal ones.
- Example: 1 node owns 16 tokens. When a 2nd node joins, Q doubles to 32 and the new node steals 16 at random. When a 3rd joins, Q doubles to 64 and the new node steals about 21. Q doubles again when the 5th node joins (128 tokens, and the new node steals about 25).

**Keeping copies of the ring map current:**

- Every request between nodes carries the sender's ring version. A node that receives a request with an older version replies with a "stale ring" error, and the sender fetches the latest map from the gateway before retrying.
- Clients do not hold the ring map. They only talk to the load balancer (§2.4).

**Why the paper avoids this, and what we accept:**

- The paper avoids central control because it caused outages at Amazon. A single gateway is a single point of failure.
- Our mitigation: because the gateway is off the read/write path, a gateway outage only blocks membership changes. Reads and writes keep working on cached ring maps.
- In exchange, we get one correct ring map, faster and simpler joins, and balanced token placement.

**To fill:**

- Whether the gateway is replicated (e.g., Raft or etcd) or a single instance
- Node removal and permanent failure: how the gateway reassigns that node's tokens

---

## 3. Write path

1. The client calls `put(key, context, object)`. The context holds the version being updated and its vector clock, which is used to track causality.
2. The load balancer sends the request to a node G, which hashes the key to find the preference list. G hands the write to the token's primary, or to a replica if the primary is down (§2.4). That node is the **coordinator**.
3. The coordinator (e.g., B) stores the write and forwards it to the rest of the preference list (C and D when N = 3).
4. The write succeeds once **W** replicas acknowledge it.
5. If preferred replicas are unavailable, a **sloppy quorum** uses substitute nodes. **Hinted handoff** later moves the data to the intended nodes once they recover.
6. **Our position: W = 1**, so that a write never fails while at least one node is up. One acknowledgement counts as success, and the update spreads to other replicas over time or is merged during reconciliation.
    - With W = 1, the write has succeeded as soon as the coordinator stores it.
7. **Write timeout: 500 ms.** If fewer than W nodes acknowledge in time, the client gets a timeout error. With W = 1, this means that no acknowledgement arrived at all.
    - A timeout means **"outcome unknown"**, not "failed". Some replicas may have stored the write. They keep it, and it spreads to the others as usual.
    - The client can retry. A retry may create a concurrent version, which is reconciled on a later read (§4).

**Updating the vector clock:**

- A vector clock is a list of (node, counter) pairs.
- The coordinator copies the clock from the request's context and adds 1 to its own counter. If it has no entry yet, it adds one starting at 1. Example: B coordinates a write whose context is [(B, 1)], so the new version gets [(B, 2)].
- The context is empty only for a new key. To update an existing key, the client must `get` it first and pass back the context.
- Two versions with the **same clock but different values** are treated as concurrent, and both are kept. This happens when two clients write from the same context through the same coordinator.
- *Known gap:* if a client has seen only one of those two versions and writes again, its new clock also looks newer than the version it never saw, and that version is dropped.

---

## 4. Read path and reconciliation

1. The client requests a key. A node (G) coordinates the read (server-driven coordination).
2. G hashes the key and sends read requests to all N replicas in the preference list.
3. Each replica returns its version(s) of the object together with its context (vector clock).
4. G waits for **R** responses, then does **syntactic reconciliation**. It uses vector clocks to find which versions are causally related and drops the older ones.
5. If fewer than R respond, G keeps going down the preference list to find nodes holding hinted data. Example: E holds data meant for C, which is down.
6. If G still has fewer than R responses at the **read timeout (500 ms)**, the read fails and the client gets an error.
7. If the read succeeds, G returns every version it could not reconcile (concurrent versions). There is no default merge: merging is the client's job.
8. The client does **semantic reconciliation** by merging the conflicting versions into one.
    - Our merge policy keeps data, at the cost of possibly bringing back items that were deleted.
9. The client writes the merged version back as a new `put`. Its vector clock marks it as later than every version it merged.

**Read repair.** After answering the client, G compares the versions each replica returned. It sends any replica that was out of date the versions it is missing. This adds no delay to the read.

**Vector clock truncation.** Each (node, counter) pair also stores the time it was last updated. When a clock grows past **10 pairs**, the coordinator drops the oldest pair, as the paper does. The cost is that an older version can occasionally look concurrent, so the client gets an extra version to merge.

---

## 5. Consistency-sensitive reads

Some operations cannot tolerate eventual consistency, for example a read that comes right before an irreversible action. For those reads, the client sets a higher R.

- **R is a per-cluster default (R = 2) with an optional per-request override.** Ordinary reads use the default. A critical read passes its own R in the `get` call (e.g., R = 3).
- **How high R must be.** A read is sure to overlap the latest acknowledged write only if R + W > N. With N = 3 and W = 1, that requires R = 3.
- **No substitutes.** A critical read counts only answers from the N nodes in the token's preference list. If too few of them answer before the read timeout, the read fails. A substitute node holding hinted data does not count.
- **Remaining gap.** If a substitute node accepted the latest write and has not handed it back yet, a critical read can still miss it.
- **Tradeoff.** Critical reads are slower, and they fail when a needed replica is down.

We considered a grace timer (waiting a little longer for extra replicas after R have answered) and dropped it. It makes a fresh read more likely but does not guarantee one.

Before acting on a critical read, the client should show or confirm the fully reconciled value (syntactic and semantic), so the action is based on a final state.

---

## 6. Configuration parameters

| Parameter | Value | Notes |
| --- | --- | --- |
| N (replicas) | 3 (example) | Configurable per instance |
| W (write quorum) | 1 | Our proposal, for always-writable |
| R (read quorum) | 2 | Per-cluster default |
| R (critical reads) | 3 | Set per request (§5) |
| Read timeout | 500 ms | §4 |
| Write timeout | 500 ms | Means "outcome unknown" (§3) |
| Tokens (virtual nodes) per node | 16 at start | Q doubles as nodes join (§2.5) |
| Vector clock size limit | 10 pairs | Oldest pair is dropped (§4) |
| Failure detection | 100 ms reply timeout, down after 3 misses, ping every 1 s | Defaults (§7) |
| Memtable flush threshold | 64 MB | Default (§2.4) |
| Compaction trigger | 4 files of similar size | Size-tiered, default (§2.4) |

---

## 7. Fault tolerance

From the slides:

- **Temporary node failure.** When a node X goes down, its replica responsibility moves to a node S further down the preference list, so there are always N copies. S keeps a hint and sends the data back to X when X recovers.
- **Sloppy quorum.** Reads and writes go to the first N *healthy* nodes, not strictly the first N in the preference list.
- **Merkle trees.** Each tree node is the hash of its children. Replicas compare trees to find which key ranges differ and transfer only those.
    - Used to limit what S sends back to X, and for anti-entropy between replicas.
    - *Check against paper: the paper uses hinted handoff for temporary failures and Merkle-tree anti-entropy for replicas that drift or failed for a long time (§4.6–4.7).*

**Failure detection (default).** Each node decides for itself which peers are down, with no cluster-wide agreement:

- If a peer does not reply within **100 ms**, the sender moves on to another node for that request.
- After **3 missed replies in a row**, the sender marks the peer as down and stops sending it requests. It then pings the peer every **1 second** and marks it as up again when it replies.
- The load balancer uses the same rules to avoid sending requests to nodes that are down.
- This only covers temporary failures. It never changes the ring map.

**Coordinator crash in the middle of a request:**

- *Read:* nothing was changed. The load balancer returns a timeout error, and the client retries.
- *Write:* the client gets a timeout error, which means "outcome unknown" (§3). If the write had reached another replica, it survives and spreads. If it was only in the coordinator's memtable, it is lost.

**Disk or data corruption.** Each block in a file on disk has a checksum, which the node verifies on every read. If a check fails, the node does not answer with that data. It copies the affected key range again from the token's other nodes through anti-entropy.

**To fill:**

- Permanent node loss: re-replication and rebalancing
- Network partitions: behavior on each side, and what happens when they heal
- Rack or data center failure: replica placement across failure domains

---

## 8. Components, SLIs and SLOs

SLOs are set on what clients experience. Component SLIs explain why an SLO
is at risk; they drive diagnosis and tickets, not pages, unless noted.

**Conventions**
- Each ratio SLI is good events / valid events over a rolling 30 days.
- Request SLIs are measured in the client library, so unreachable
  coordinators and timeouts count as failures.
- Valid events exclude malformed and unauthorized requests. Throttled
  requests count as failures if the client is within its quota.
- Latency SLIs cover objects ≤ 100 KB. Larger objects are reported separately.

### 8.1 Service SLOs

| SLI | Good event | SLO |
|---|---|---|
| Write availability | `put()` acknowledged by W nodes before the 1 s deadline; hinted replicas count | 99.99% |
| Read availability | `get()` returns a value, sibling versions, or a valid "not found" after R responses, within 1 s | 99.99% |
| Write latency | Successful `put()` completes in < 300 ms | 99.9% |
| Read latency | Successful `get()` completes in < 300 ms | 99.9% |
| Freshness | Probe `get()` issued 1 s after an acknowledged `put()` returns that version or a descendant | 99.9% |
| Replica convergence | Acknowledged write reaches all N preferred nodes within 5 min | 99.9% |
| Durability | Acknowledged probe write is still readable, or causally superseded, when audited | 100%; any loss is an incident |

Sibling versions are expected behavior, not errors. Reads that return them
are tracked in 8.2.

### 8.2 Component SLIs

| Component | SLI | Objective | What a miss suggests |
|---|---|---|---|
| Request coordinator | % of requests reaching quorum without a hinted replica | ≥ 99.9% | Node failures or a partition |
| Partitioning (consistent hashing) | % of nodes with load within 15% of the mean | ≥ 90% | Hot keys or poor token placement |
| Replication | % of key ranges with N healthy replicas on distinct physical nodes | ≥ 99.9%; page if any range has < W | Reduced durability margin |
| Versioning (vector clocks) | % of reads returning a single version | ≥ 99.9% | Concurrent writers or a partition |
| Versioning (vector clocks) | % of writes that truncate the clock | < 0.01% | Lost causality, false conflicts |
| Hinted handoff | % of hints delivered within 10 min of the target recovering | ≥ 99% | Handoff is throttled or stuck |
| Anti-entropy (Merkle trees) | % of key ranges compared with all replicas in the last 24 h | ≥ 99% | Undetected divergence |
| Membership (gossip) | % of ring changes seen by all live nodes within 60 s | ≥ 99% | Split ring views, misrouting |
| Failure detection | % of failed nodes bypassed by peers within 10 s | ≥ 99% | Slow requests during failures |
| Local storage engine | % of local reads and writes completing in < 20 ms | ≥ 99.9% | Disk saturation or compaction |

### 8.3 Error budgets and alerting

A 99.99% SLO allows 0.01% of requests to fail, equivalent to about 4.3
minutes of full outage per 30 days.

| Burn rate | Long / short window | Budget used | Action |
|---|---|---|---|
| 14.4x | 1 h / 5 min | 2% | Page |
| 6x | 6 h / 30 min | 5% | Page |
| 1x | 3 d / 6 h | 10% | Ticket |

An alert fires only when both windows exceed the burn rate. If the 30-day
budget is spent, risky releases and ring changes pause until it recovers.
Durability has no error budget.

### 8.4 Measurement

- **Request SLIs:** client-library counters and latency histograms, split by
  operation. Aggregate the histograms; never average percentiles across nodes.
- **Freshness and durability:** probes write known keys across all key ranges,
  then read them back after 1 s, 1 h, 1 day and 30 days.
- **Convergence:** sample acknowledged writes and query each preferred node
  directly, bypassing the quorum.
---

## 9. Monitoring and control UI

**To fill:**

- What the console shows (ring layout, node health, load per node, hinted-handoff backlog, ...)
- What actions it allows (add or remove nodes, trigger repair, change N/R/W, ...)
- Who can use it, and how actions are authorized

---

## 10. Observability

**To fill:**

- OpenTelemetry: what is instrumented (metrics, logs, traces) and in which components
- Prometheus: metrics exported and scrape setup
- Grafana: dashboards
- Tracing: following one request through coordinator → replicas
- Alerts tied to the SLOs in §8
- Integration with the control console (§9)

---

## 11. Testing

**Unit tests:**

- Hashing: every key maps to exactly one token, before and after Q doubles.
- Vector clocks: older, newer, concurrent, and same-clock cases, plus truncation.
- Merkle trees: equal data gives equal roots, and a difference is traced to the right key range.
- Storage engine: reads return the same result before and after a flush and a compaction, and concurrent versions are kept.
- Gateway: every token has one primary, no node holds two roles for a token, and Q doubles at the 2nd, 3rd, 5th, and 9th node.

**Integration tests:**

- A `put` followed by a `get` through the load balancer.
- A node joining while the cluster is running, with all existing keys still readable afterwards.
- Read repair bringing an out-of-date replica up to date.

**Fault injection:**

- Crash a node, a donor, and a coordinator in the middle of an operation.
- Stop the gateway and check that reads and writes keep working.
- Add slow nodes, message loss, and network partitions.

**Consistency checks:**

- Two clients writing from the same context: both versions come back.
- No acknowledged write disappears, except in the accepted W = 1 crash case (§12).
- Deleted items reappearing only through the client's merge policy (§4).

**To fill:**

- Load and latency tests against the SLOs

---

## 12. Devil's advocate review and open questions

Notes from converting the slides:

- *Merkle trees vs. hinted handoff:* see the note in §7.
- *Central gateway:* a deliberate departure from the paper's gossip-based membership (§2.5). It is a single point of failure for membership changes.
- *W = 1 with no write-ahead log:* a write can be acknowledged while it exists only in one node's memtable. If that node crashes before replicating it, the write is lost even though the client was told it succeeded. This is a known, accepted risk: whoever chooses W = 1 takes it on. A higher W avoids it (§2.4, §3).

**To fill:**

- What could break? (e.g., W = 1 and the only acknowledging node dies before replicating)
- What did we not consider?