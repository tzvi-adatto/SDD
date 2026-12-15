# Amazon Dynamo: Design Spec (Draft)

Ari & Tzvi · Draft of 2026-12-03

> Built from our Dynamo presentation slides. Items marked **To fill** are open. Notes in *italics* flag spots where the slides may need checking against the paper.

---

## 1. Overview and scope

Dynamo is a highly available, eventually consistent key-value store. Write availability comes before strong consistency: a write should succeed even during node failures or network partitions.

Client API:

- `get(key)` returns one or more versions of the object, plus a **context**.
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
- **Replica sets change only when the total number of tokens (Q) changes** (§2.5). When a primary donates a token to a new node, only the primary changes. The token's replicas stay the same, so no replica data moves.

**Choosing replicas (gateway logic):**

- **One role per node per token.** A node is never both the primary and a replica of the same token, so every token has N distinct copies. When a new node steals tokens (§2.5), the gateway only picks tokens the node does not already replicate.
- **Least-loaded first.** When the gateway assigns a replica, it picks the node holding the fewest replica assignments, breaking ties at random.
- **Fewer than N nodes.** While the cluster has fewer than N nodes, tokens have as many replicas as the cluster allows. The gateway adds the missing replicas as nodes join. This is the only time replicas are added without Q changing.
- **When Q doubles:**
    1. Each token splits in half. Both halves keep the parent's primary and replicas, so no data moves at the split.
    2. The gateway then rebalances replicas. It moves replica assignments from the nodes holding the most replicas to the nodes holding the fewest, usually the newest nodes. It stops when every node holds about Q × (N−1) ÷ (number of nodes) replicas.
    3. For each moved replica, the new replica copies the token's data from the primary. The old replica deletes its copy only after the gateway publishes the new ring version, the same rule donors follow (§2.5).
- **Tradeoff:** a node that joins without causing a doubling becomes a primary for its stolen tokens but holds no replicas until the next doubling. Since Q doubles each time the node count passes a power of two, this imbalance lasts until the cluster's size next doubles.

### 2.4 Request routing

**Server-driven (load balancer).** The load balancer sends the request to an arbitrary node G. This choice does not use the key's hash. G hashes the key to find the preference list.
    - Read: G coordinates the read itself.
    - Write: G hands the write to a member of the preference list (e.g., B, C, or D) to coordinate.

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
5. A failed donor that comes back learns that it is no longer the primary when it next receives a newer ring map. It then deletes its copy of the token, as in step 6 above.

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
- Clients get the ring map from the gateway (or any node) at startup, and refresh it when they receive a "stale ring" error.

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
2. The request reaches a node, via the load balancer or directly. That node hashes the key to find the preference list.
3. The coordinator (e.g., B) stores the write and forwards it to the rest of the preference list (C and D when N = 3).
4. The write succeeds once **W** replicas acknowledge it.
5. If preferred replicas are unavailable, a **sloppy quorum** uses substitute nodes. **Hinted handoff** later moves the data to the intended nodes once they recover.
6. **Our position: W = 1**, so that a write never fails while at least one node is up. One acknowledgement counts as success, and the update spreads to other replicas over time or is merged during reconciliation.
    - Only if **zero** nodes acknowledge before the timeout does the client get an error (e.g., "write failed, please retry").

**To fill:**

- Write timeout value
- How the coordinator updates the vector clock
- What happens to replicas that stored the write after the client already got a timeout

---

## 4. Read path and reconciliation

1. The client requests a key. A node (G) coordinates the read (server-driven coordination).
2. G hashes the key and sends read requests to all N replicas in the preference list.
3. Each replica returns its version(s) of the object together with its context (vector clock).
4. G waits for **R** responses, then does **syntactic reconciliation**. It uses vector clocks to find which versions are causally related and drops the older ones.
5. If fewer than R respond, G keeps going down the preference list to find nodes holding hinted data. Example: E holds data meant for C, which is down.
6. If G still has fewer than R responses, the read fails and the client gets an error.
7. If the read succeeds, G returns every version it could not reconcile (concurrent versions).
8. The client does **semantic reconciliation** by merging the conflicting versions into one.
    - Our merge policy keeps data, at the cost of possibly bringing back items that were deleted.
9. The client writes the merged version back as a new `put`. Its vector clock marks it as later than every version it merged.

**To fill:**

- Read timeout value
- Whether stale replicas are repaired during reads (read repair)
	I think we should add read repair- doesn't seem very difficult?
- Vector clock growth and truncation policy
- Default merge behavior if the client provides none
	What? Don't we just return everything and its the client's job to deal with it?

---

## 5. Consistency-sensitive reads

Some operations cannot tolerate eventual consistency, for example a read that comes right before an irreversible action. For those reads we proposed two options:

1. **Per-operation R.** Use a higher R for critical reads (e.g., R = 3) than for ordinary reads (e.g., R = 2). This trades some speed for consistency.
2. **Grace timer.** Keep the normal R, but add a timer that is separate from the read timeout.
    - Before the timer runs out (e.g., 200 ms), keep listening for extra replicas even after R have answered.
    - When the timer runs out: if at least R have answered, the read succeeds. Otherwise keep waiting.
    - When the read timeout is reached (e.g., 500 ms): if fewer than R have answered, the read fails.

Before acting on a critical read, the client should show or confirm the fully reconciled value (syntactic and semantic), so the action is based on a final state.

**To fill:**

- Which option(s) we implement
- Whether R can be set per request in the API
	I thought in general R should be a per cluster value.

---

## 6. Configuration parameters

| Parameter | Value from slides | Notes |
| --- | --- | --- |
| N (replicas) | 3 (example) | Configurable per instance |
| W (write quorum) | 1 | Our proposal, for always-writable |
| R (read quorum) | 2 | Default reads |
| R (critical reads) | 3 | Option 1 in §5 |
| Read grace timer | 200 ms (example) | Option 2 in §5 |
| Read timeout | 500 ms (example) | |
| Write timeout | **To fill** | |
	There can be no such thing as a write timeout- if the leader gets it, the write succeeded.
| Tokens (virtual nodes) per node | 16 at start | Q doubles as nodes join (§2.5) |
| Memtable flush threshold | 64 MB | Default (§2.4) |
| Compaction trigger | 4 files of similar size | Size-tiered, default (§2.4) |

---

## 7. Fault tolerance

From the slides:

- **Temporary node failure.** When a node Q goes down, its replica responsibility moves to a node S further down the preference list, so there are always N copies. S keeps a hint and sends the data back to Q when Q recovers.
- **Sloppy quorum.** Reads and writes go to the first N *healthy* nodes, not strictly the first N in the preference list.
- **Merkle trees.** Each tree node is the hash of its children. Replicas compare trees to find which key ranges differ and transfer only those.
    - Used to limit what S sends back to Q, and for anti-entropy between replicas.
    - *Check against paper: the paper uses hinted handoff for temporary failures and Merkle-tree anti-entropy for replicas that drift or failed for a long time (§4.6–4.7).*

**To fill:**

- Failure detection: how a node decides a peer is down
- Membership: handled by the gateway, see §2.5 (node removal still open)
- Permanent node loss: re-replication and rebalancing
- Coordinator crash in the middle of a read or write
- Network partitions: behavior on each side, and what happens when they heal
- Rack or data center failure: replica placement across failure domains
- Disk or data corruption

---

## 8. Components, SLIs and SLOs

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
read/sec
write/sec
read success rate -amt that need reconciliation or fail
write success rate- amt that succeed
read latency
write latency
durability
time to perform hinted handoff


**To fill:**

- Missing components (membership, failure detection, storage engine, ...)
- SLIs and SLOs for each component

---

## 9. Monitoring and control UI

**To fill:**

- What the console shows (ring layout, node health, load per node, hinted-handoff backlog, ...)
- What actions it allows (add or remove nodes, trigger repair, change N/R/W, ...)
- Who can use it, and how actions are authorized

---

## 10. Observability

**To fill:**

- OpenTelemetry: what is instruoymented (metrics, logs, traces) and in which components
- Prometheus: metrics exported and scrape setup
- Grafana: dashboards
- Tracing: following one request through coordinator → replicas
- Alerts tied to the SLOs in §8
- Integration with the control console (§9)

---

## 11. Testing

**To fill:**

- Unit tests (hashing, vector clocks, Merkle trees, reconciliation)
- Integration tests (multi-node read and write paths)
- Fault injection: node crashes, partitions, slow nodes, message loss
- Consistency checks: conflicting writes, lost updates, deleted data reappearing
- Load and latency tests against the SLOs

---

## 12. Devil's advocate review and open questions

Notes from converting the slides:

- *Write coordinator:* §2.2 says the owning node (B) coordinates its range. §2.4 says any of B, C, or D can coordinate a write. Decide which applies.
- *Merkle trees vs. hinted handoff:* see the note in §7.
- *Central gateway:* a deliberate departure from the paper's gossip-based membership (§2.5). It is a single point of failure for membership changes.
- *W = 1 with no write-ahead log:* a write can be acknowledged while it exists only in one node's memtable. If that node crashes before replicating it, the write is lost even though the client was told it succeeded. This is a known, accepted risk: whoever chooses W = 1 takes it on. A higher W avoids it (§2.4, §3).

**To fill:**

- What could break? (e.g., W = 1 and the only acknowledging node dies before replicating)
- What did we not consider?