# Amazon Dynamo: Design Spec (Draft)

Ari & Tzvi · Draft of 2026-12-03

> Built from our Dynamo presentation slides. Items marked **Default** were open and are now settled: *(paper §x)* means the value or approach comes from the Dynamo paper, and *(ours)* means the paper does not specify it and we chose it. Notes in *italics* flag spots where the slides may need checking against the paper.

---

## 1. Overview and scope

Dynamo is a highly available, eventually consistent key-value store. Write availability comes before strong consistency: a write should succeed even during node failures or network partitions.

Client API:

- `get(key)` returns one or more versions of the object, plus a **context**. It takes an optional **R** for critical reads (§5).
- `put(key, context, object)` writes a new version. The context identifies the version being updated and carries its vector clock. A successful `put` returns the new version's context.

**Goals (Default, paper §1–2):**

- **Always writable.** A write is accepted during node failures and network partitions.
- **Fast at the tail.** 99.9% of reads and writes finish within 300 ms.
- **Incremental scaling.** Nodes are added one at a time, while the cluster keeps serving requests.
- **Tunable.** N, R, and W are set per cluster to trade off availability, consistency, durability, and speed.
- **Self-repairing.** Replicas that miss updates catch up without manual work.

**Non-goals (Default):**

- Operations across several keys, transactions, isolation, queries, or a relational schema *(paper §2.1)*.
- Strong consistency by default. Critical reads (§5) are the only stricter option.
- Authentication, authorization, or protection from malicious nodes. The cluster runs on a trusted network *(paper §2.1)*.
- A separate `delete` operation. The API has only `get` and `put`; an application removes an item by writing a new version without it *(paper §4.1, §4.4)*.
- Nodes of different capacity. Every node is assumed to be equal *(ours; departs from paper §2.3, because §2.5 gives every node about the same share)*.

**Target scale (Default):**

- **Design target:** up to hundreds of nodes per cluster *(paper §2.1)*.
- **Tested size:** 30 nodes with N = 3 *(the paper's load-balancing experiment, §6.2)*, 1 million keys *(ours)*, and a peak of 500 requests per second *(the paper's example SLA, §2.2)*.

**Data model limits (Default):**

- Keys and values are opaque byte arrays. The MD5 hash of the key gives its 128-bit position on the ring *(paper §4.1)*.
- A value is at most **1 MB**. The paper targets objects "usually less than 1 MB" (§2.1); we enforce it as a limit.
- A key is at most **1 KB** *(ours)*.
- A `put` over either limit is rejected with an error before anything is stored.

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
- **Replica sets change only when a node joins or is permanently removed.** On a join, the gateway moves just enough replicas to give the new node an equal share (see "Rebalancing replicas" below). A donation by itself changes only the token's primary.

**Substitute nodes.** When a node in the preference list is down, a substitute stands in for it. To find one, start at the token and walk **clockwise** around the ring, looking at the primary of each token passed:

- Skip any node that is down, is already in the token's preference list, or was already picked as a substitute for this request. The first node left is the substitute.
- If several preference-list nodes are down, keep walking to find one substitute for each, in preference-list order.
- Stop after one full turn. If there are not enough healthy nodes, the request continues with the nodes that were found.

Every node walks the same ring map, so nodes that agree on which peers are down pick the same substitutes. Nodes that disagree may pick different ones; hinted handoff and anti-entropy (§7) still bring the data back. A substitute is temporary and is never added to the ring map. This follows the paper's clockwise walk (§4.6), starting from our per-token preference lists.

**Choosing replicas (gateway logic):**

- **One role per node per token.** A node is never both the primary and a replica of the same token, so every token has N distinct copies. When a new node steals tokens (§2.5), the gateway only picks tokens the node does not already replicate.
- **Spread across failure domains.** Where possible, the N copies of a token are in different failure domains (§7). This rule comes before the least-loaded rule.
- **Least-loaded first.** When the gateway assigns a replica, it picks the node holding the fewest replica assignments, breaking ties at random.
- **Fewer than R nodes.** Reads need R answers, so they fail until the cluster has at least R nodes. Writes still succeed with W = 1.
- **Fewer than N nodes.** While the cluster has fewer than N nodes, tokens have as many replicas as the cluster allows. The gateway adds the missing replicas as nodes join. If a token still needs the donor's copy to reach its number of copies, the **donor stays on as a replica** and deletes nothing. Example: with N = 3, when a 3rd node joins, every node ends up holding every token, so donors only give up the primary role.
- **When Q doubles:** each token splits in half. Both halves keep the parent's primary and replicas, so no data moves at the split.
- **Rebalancing replicas (on every join):**
    1. After the new node's primary tokens are chosen, and after any doubling, the gateway moves replica assignments from the nodes holding the most replicas **to the new node**. A join never moves a replica between two existing nodes.
    2. It stops when the new node holds about Q × (N−1) ÷ (number of nodes) replicas. The rules above still apply to every move.
    3. **One join gives each token at most one new holder**, counting both stolen tokens and moved replicas. Otherwise a read with R = 2 could reach only new nodes and miss existing data. In our simulation this rule did not change the load balance.
    4. For each moved replica, the new replica copies the token's data from the primary. The old replica deletes its copy only after the gateway publishes the new ring version and a final comparison finishes, the same rule donors follow (§2.5).
- **Tradeoff:** every join copies replica data as well as stolen tokens, so joins take longer. In our simulation, a join moved about 25% of all replicas at 4 nodes but only about 3% at 30. In return, load stays even at every cluster size (§8).

### 2.4 Request routing

**Server-driven (load balancer).** The load balancer sends the request to an arbitrary node G. This choice does not use the key's hash. G hashes the key to find the preference list.

- Read: G coordinates the read itself.
- Write: G hands the write to the token's **primary** (e.g., B) to coordinate. If the primary is down, G hands it to one of the token's replicas (C or D) instead. If the whole preference list is down, G hands it to the first substitute node (§2.3). Using one coordinator whenever possible creates fewer conflicting versions.

This is the only routing option. Clients never see the ring map and never contact nodes directly.

**How the load balancer knows the nodes.** It registers with the gateway, which sends it the list of node addresses on every change. It does not get the ring map. It saves the list to disk, so it can restart while the gateway is down.

**Transport:**

- **Client → load balancer: HTTP.** External clients send `get` and `put` requests over HTTP to the load balancer. The load balancer is separate from the gateway (§2.5).
- **Load balancer → node, and node → node: TCP.** The load balancer forwards each request to a node over TCP. Nodes also use TCP to talk to each other: forwarding writes, replica reads, hinted handoff, and anti-entropy. A message over 8 MB is sent in several parts, because a key can have many conflicting versions of up to 1 MB each.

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

1. Start the gateway first. On its first start it has an empty ring map. After a restart it loads the saved one (see "Gateway replication" below).
2. Start storage nodes independently, each running in its own thread. Each node is configured with the gateway's address.
3. On startup, each node registers with the gateway ("I exist, here is my address").
4. The gateway assigns the node tokens and replies with the node's tokens and the current ring map.

**Adding a node later (manually created):**

1. The new node starts and registers with the gateway, the same way as at startup.
2. The gateway picks tokens for it **at random** from the existing nodes (see "Token scheme" below). Each node that gives up tokens is a **donor**. The gateway also picks the replicas that the new node will hold (§2.3).
3. The gateway contacts each donor **directly** (no gossip): "tokens X, Y are now owned by the new node."
4. Each donor streams the data for those tokens to the new node, then confirms to the gateway.
5. The new node copies the data for its replicas from each token's primary, or from another replica if the primary fails. If no copy can be made, that replica stays where it was, or stays missing if the token had too few copies, and the gateway retries later. The new ring map may be published with that copy missing.
6. Once all donors and replica copies are confirmed or postponed, the gateway increments the ring version and pushes the new ring map to all nodes.
7. After the new ring version is published, each donor and old replica compares the token **once more** with its new holder, using Merkle trees (§7), and sends anything missing. This catches writes that arrived after the copy. Only then does it delete its data. A donor that still has a role for the token in the new ring map keeps its copy (§2.3).

**If a donor fails before it finishes donating:**

1. The gateway asks the donor **once more**.
2. If that fails too, the gateway asks a **backup**: one of the token's replicas, which holds the same data (§2.3). The backup streams the token's data to the new node and confirms to the gateway.
3. If that backup also fails, the gateway tries the token's other replicas in turn.
4. If no node holding the token responds, the token stays with its current primary, and the gateway retries the transfer every **60 seconds** *(ours)*. The new node still joins with its other tokens.
5. A failed donor that comes back learns that it is no longer the primary when it next receives a newer ring map. Before deleting anything, it syncs the token with the new primary using Merkle trees (§7), because it may hold writes that no other node has. It deletes its copy only after the sync finishes.

**If a node restarts after an outage:**

- Each node creates a permanent **node ID** the first time it starts and saves it to disk. It sends this ID whenever it registers.
- If the gateway finds the ID in the ring map, the node **keeps its existing tokens and replicas**. Nothing is reassigned. If the node's address changed, the gateway updates it in a new ring version.
- The node gets the writes it missed through hinted handoff and anti-entropy (§7).
- If the gateway is down, the node starts with its saved ring map and registers when the gateway returns.
- A node that lost its disk has no ID, so it joins as a new node. An administrator removes the old ID as a permanent loss.

Startup and adding a node use the same algorithm. The first node to register gets every token, and each later node takes a share from the existing nodes.

**Token scheme (gateway logic):**

- The ring is divided into **Q equal-sized tokens**. The gateway starts with Q = 16, so the first node owns all 16.
- Each node should own at least **16 tokens**. When a new node joins, the gateway checks whether Q ÷ (number of nodes) is still at least 16.
- If it is not, the gateway **doubles Q** by splitting every token in half. A split does not move any data: both halves stay with the node that owned the original token. The gateway increments the ring version and publishes the new map.
- The gateway does **not** reshuffle the whole ring. The new node **steals** about Q ÷ (number of nodes) tokens, picked at random from all tokens owned by existing nodes. Only the stolen tokens change primary, through the donor process above. The new node also takes about Q × (N−1) ÷ (number of nodes) replicas (§2.3). Everything else stays where it is.
- Because the picks are random, nodes end up with roughly equal shares, not exactly equal ones.
- Example: 1 node owns 16 tokens. When a 2nd node joins, Q doubles to 32 and the new node steals 16 at random. When a 3rd joins, Q doubles to 64 and the new node steals about 21. Q doubles again when the 5th node joins (128 tokens, and the new node steals about 25).

**Keeping copies of the ring map current:**

- Every request between nodes carries the sender's ring version. A node that receives a request with an older version replies with a "stale ring" error, and the sender fetches the latest map from the gateway before retrying. If the gateway is down, the sender gets the newer map from the node that sent the error.
- If the **receiver** has the older version, it gets the newer map first, from the gateway or from the sender, and then handles the request. If it cannot get one, it uses the map it has.
- Clients do not hold the ring map. They only talk to the load balancer (§2.4).

**Why the paper avoids this, and what we accept:**

- The paper avoids central control because it caused outages at Amazon. A single gateway is a single point of failure.
- Our mitigation: because the gateway is off the read/write path, a gateway outage only blocks membership changes. Reads and writes keep working on cached ring maps.
- In exchange, we get one correct ring map, faster and simpler joins, and balanced token placement.

**Gateway replication (Default, ours):** the gateway is a **single instance**, not replicated. The paper has no gateway, so it gives no default.

- The gateway saves the ring map and a timestamped history of membership changes to disk before publishing them. The paper's nodes keep the same kind of history (§4.8.1).
- After a crash, the gateway restarts, loads the saved map, and continues. Until then, membership changes wait and reads and writes continue.
- Each node also saves its latest ring map to disk. If the gateway's disk is lost, the administrator starts it with a **"recover"** option. It collects the nodes' saved maps for **10 seconds** and restores the one with the highest version number. The option is needed because a gateway that lost its disk looks the same as one starting for the first time.

**Node removal and permanent failure (Default, based on paper §4.8.1, §4.9, and §6.2):**

- **Removal is always an explicit administrator action** (§9). An outage alone never removes a node, because outages are usually temporary.
- **The administrator says whether the node is lost.** The gateway does not guess, because a node that does not answer may only be cut off. A normal removal is for a running node. If that node stops answering, the removal waits until it returns or the administrator marks it as lost. If a node marked as lost still answers the gateway, the request is refused.
- For each token where the removed node was the **primary**, the gateway promotes one of the token's replicas, picked at random. The replica already holds the data. *(Departs from the paper, which gives the tokens to random remaining nodes. Promoting a replica avoids copying the data before it can be served.)*
- For each copy that is now missing, the gateway picks a new replica using the rules in §2.3. The new replica copies the data from the primary, or from another replica if the primary fails. It joins the preference list in a new ring version once the copy is complete. Anti-entropy picks up writes that arrived during the copy.
- **Normal removal.** The node keeps its roles until the copies are complete and the new ring version is published. Then it shuts down.
- **Removal of a lost node.** The gateway publishes the promotions at once. Affected tokens have N−1 copies until the new replicas finish.
- Hints held for the removed node are delivered to the token's current primary instead.
- If fewer than N nodes remain, tokens have as many copies as the cluster allows.
- Q never shrinks when nodes leave.
- A removed node that comes back registers as a new node. Before deleting old data, it syncs that data with the current primaries, the same way a failed donor does.

---

## 3. Write path

1. The client calls `put(key, context, object)`. The context holds the version being updated and its vector clock, which is used to track causality.
2. The load balancer sends the request to a node G, which hashes the key to find the preference list. G hands the write to the token's primary, or to a replica if the primary is down (§2.4). That node is the **coordinator**.
3. The coordinator (e.g., B) stores the write and forwards it to the rest of the preference list (C and D when N = 3).
4. The write succeeds once **W** replicas acknowledge it.
5. If preferred replicas are unavailable, a **sloppy quorum** uses substitute nodes, found by walking clockwise (§2.3). **Hinted handoff** later moves the data to the intended nodes once they recover.
6. **Our position: W = 1**, so that a write never fails while at least one node is up. One acknowledgement counts as success, and the update spreads to other replicas, normally within 1 second (§8.1), or is merged during reconciliation. Until it spreads, a `get` can return the previous value, even to the client that wrote it.
    - With W = 1, the write has succeeded as soon as the coordinator stores it.
7. **Write timeout: 500 ms.** If fewer than W nodes acknowledge in time, the client gets a timeout error. With W = 1, this means that no acknowledgement arrived at all.
    - A timeout means **"outcome unknown"**, not "failed". Some replicas may have stored the write. They keep it, and it spreads to the others as usual.
    - If **no node can be reached** at all, the write was definitely not stored. The client gets a separate **"unavailable"** error instead of "outcome unknown".
    - The client can retry. A retry may create a concurrent version, which is reconciled on a later read (§4).

**Updating the vector clock:**

- A vector clock is a list of (entry ID, counter) pairs. An **entry ID** names the node that created the entry and is never reused. It has three parts: the node's ID, a **run number** that the node saves to disk and raises each time it starts, and a number that goes up with each entry the node creates.
- The coordinator handles writes to the same key one at a time. It copies the clock from the request's context, then does one of two things:
    - **Continue an entry.** If the context holds the coordinator's own latest counter for this key, the coordinator adds 1 to it. Example: B's latest is [(B1, 1)] and the context is [(B1, 1)], so the new version gets [(B1, 2)].
    - **Start a new entry** at counter 1 in every other case. Example: B already stores [(B1, 3)] and a client writes with the old context [(B1, 1)]. The new version gets [(B1, 1), (B2, 1)]. Neither clock covers the other, so both versions are kept as concurrent.
- The coordinator may continue an entry only if it created that entry itself and has held the token's data without a break since then. It starts a new entry after a restart, after giving up and regaining the token, after dropping damaged data for the token, and whenever it coordinates as a substitute. In those cases it may have forgotten its latest counter.
- "Latest" means the highest counter for that entry in any version of the key that the coordinator stores.
- The context is empty only for a new key. To update an existing key, the client passes back the context from its latest `get` or successful `put`. Returning the context from `put` lets a client update twice in a row without conflicting with its own write. After a timeout there is no new context, so the client must `get` the key again.
- A write with an **out-of-date or empty context** on an existing key is therefore kept as a concurrent version. It is never dropped as old.
- **This departs from the paper**, which uses one entry per node (§4.4). With one entry per node, a write from an old context could get a clock that looked older than the stored version, so it was dropped even though the client was told it succeeded. *What we gain:* a version is dropped only if the writer of a newer version had seen it. *What we give up:* clocks grow after restarts and conflicts (§4), and the coordinator must read a key's stored versions before each write, which makes writes slower. The load tests measure this cost (§11).

---

## 4. Read path and reconciliation

1. The client requests a key. A node (G) coordinates the read (server-driven coordination).
2. G hashes the key and sends read requests to all N replicas in the preference list.
3. Each replica returns its version(s) of the object together with its context (vector clock).
4. G waits for **R** responses, then does **syntactic reconciliation**. It uses vector clocks to find which versions are causally related and drops the older ones. This is automatic: the application does nothing.
5. If fewer than R respond, G asks the substitute nodes, found by walking clockwise (§2.3), because they may hold hinted data. Example: E is the substitute for C, which is down, so E holds data meant for C.
6. If G still has fewer than R responses at the **read timeout (500 ms)**, the read fails and the client gets an error.
7. If the read succeeds, G returns every version it could not reconcile (concurrent versions). There is no default merge: merging is the client's job.
8. The client does **semantic reconciliation** by merging the conflicting versions into one. This is **never automatic**: the application calls the client library's **"merge and save"** operation when it chooses. Until then, the versions stay in conflict and reads keep returning all of them.
    - The store treats values as raw bytes, so the **application supplies the merge function** and the client library calls it. The library includes one example for sets, such as shopping carts, that keeps every item found in any version.
    - Our merge policy keeps data, at the cost of possibly bringing back items that were deleted.
9. "Merge and save" writes the merged version back as a new `put`. Its vector clock marks it as later than every version it merged. It returns the new context, as any `put` does.

**Read repair.** After answering the client, G compares the versions each replica returned. It sends any replica that was out of date the versions it is missing. This adds no delay to the read.

**No limit on vector clock size (departs from the paper).** The paper drops the oldest pair once a clock passes 10 pairs (§4.4). We never drop pairs. Merging needs them: if a merge of more than 10 conflicting versions dropped some, its clock would no longer cover every version it merged, and the conflict could never be resolved. In our simulation, 11 conflicting versions always left 2, however often they were merged. *What we gain:* a merge always replaces every version it covers. *What we give up:* clocks keep growing, usually by one pair each time a coordinator restarts or a client writes with an out-of-date context. A pair takes about 40 bytes. Clock size is measured so that growth is noticed (§8.2).

---

## 5. Consistency-sensitive reads

Some operations cannot tolerate eventual consistency, for example a read that comes right before an irreversible action. For those reads, the client sets a higher R.

- **R is a per-cluster default (R = 2) with an optional per-request override.** Ordinary reads use the default. A critical read passes its own R in the `get` call (e.g., R = 3).
- **Allowed values.** R must be from 1 to N; any other value is rejected as an invalid request. A read whose R is **above the cluster default** is a critical read. A read with a lower or equal R is an ordinary read.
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
| Vector clock size | No limit | Departs from the paper (§4) |
| Maximum value size | 1 MB | Default (§1) |
| Maximum key size | 1 KB | Default (§1) |
| Anti-entropy interval | 10 minutes per token | Default (§7) |
| Hint delivery check | Every 10 s | Default (§7) |
| Background work limit | Slow down when p99 storage reads near 50 ms | Default (§7) |
| Failure detection | 100 ms reply timeout, down after 3 misses, ping every 1 s | Defaults (§7) |
| Memtable flush threshold | 64 MB | Default (§2.4) |
| Compaction trigger | 4 files of similar size | Size-tiered, default (§2.4) |

---

## 7. Fault tolerance

From the slides:

- **Temporary node failure.** When a node X goes down, its replica responsibility moves to a substitute node S, the next healthy node clockwise (§2.3), so there are N copies whenever enough healthy nodes exist. S keeps the data separately, with a hint naming X. Every 10 seconds *(ours)* S checks whether X is back. Once X confirms it has the data, S deletes its copy.
- **Sloppy quorum.** Reads and writes go to the healthy nodes in the preference list, plus a clockwise substitute for each one that is down. Critical reads are the exception (§5).
- **Merkle trees.** Each tree node is the hash of its children. Replicas compare trees to find which key ranges differ and transfer only those.
    - Used for anti-entropy between replicas and for the final comparison after a transfer (§2.5).
    - *Not used for hints.* S holds only some of a token's keys, so its tree would never match X's. Instead, S first sends a short fingerprint (hash) of each version and then sends only the versions X lacks. This replaces the slides' use of Merkle trees here.
    - Every token's replicas compare trees at least once every 10 minutes *(ours)*.
    - *Checked against the paper: it uses hinted handoff for temporary failures and Merkle-tree anti-entropy for replicas that drift or failed for a long time (§4.6–4.7).*

**Failure detection (default).** Each node decides for itself which peers are down, with no cluster-wide agreement:

- If a peer does not reply within **100 ms**, the sender moves on to another node for that request.
- A node that is asked to **coordinate** a request may need longer than that, so it replies **"accepted"** at once. The 100 ms limit applies to that reply, and the 500 ms timeout applies to the whole request.
- After **3 missed replies in a row**, the sender marks the peer as down and stops sending it requests. It then pings the peer every **1 second** and marks it as up again when it replies.
- The load balancer uses the same rules to avoid sending requests to nodes that are down.
- This only covers temporary failures. It never changes the ring map.

**Coordinator crash in the middle of a request:**

- *Read:* nothing was changed. The load balancer returns a timeout error, and the client retries.
- *Write:* the client gets a timeout error, which means "outcome unknown" (§3). If the write had reached another replica, it survives and spreads. If it was only in the coordinator's memtable, it is lost.

**Disk or data corruption.** Each block in a file on disk has a checksum, which the node verifies on every read. If a check fails, the node does not answer with that data. It copies the affected key range again from the token's other nodes through anti-entropy.

**Permanent node loss (Default):** an administrator removes the node, and the gateway promotes replicas and rebuilds the missing copies (§2.5).

**Network partitions (Default, paper §3.3, §4.5–4.7):**

- **During a partition**, each side treats the nodes it cannot reach as down and uses clockwise substitutes for them.
    - *Writes* succeed on both sides, because W = 1 needs only one reachable node.
    - *Reads* succeed on a side that has at least R reachable nodes. They may be out of date. If no reachable node holds the key, the client gets "not found" even though the other side may have it.
    - *Critical reads* (R = 3) fail on any side that cannot reach all N nodes in the token's preference list.
    - *Membership changes* need the gateway, so a side without it keeps using its cached ring map.
- **After it heals**, pings mark the peers as up again, nodes fetch the latest ring map if theirs is old, and substitutes deliver their hints. Read repair and anti-entropy fix what remains. If both sides wrote the same key, both versions are kept and the client merges them (§4).
- Administrators should not remove nodes because of a partition; the nodes are still alive.

**Rack or data center failure (Default, paper §4.6):** the paper spreads each key's copies across data centers.

- Each node registers with a **failure domain** label, such as a rack or data center name.
- The gateway places a token's N copies in N different domains. If there are fewer than N domains, it spreads the copies as evenly as it can. It applies this both when it picks replicas and when a new node steals tokens.
- With N copies in N domains, losing one whole domain leaves N−1 copies, so default reads and writes continue.
- Substitutes are picked by the clockwise walk alone, without looking at domains *(ours)*.
- If no labels are set, all nodes count as one domain and this rule has no effect.

**Background work (Default, paper §6.5):** streaming, hinted handoff, anti-entropy, and compaction must not slow down client requests. Each node watches its 99th percentile storage read time over the last 60 seconds and slows background work as it gets close to 50 ms.

---

## 8. Components, SLIs and SLOs

Service SLOs are set on what clients experience. Component targets explain why a service SLO is at risk. Targets marked *(paper)* use a figure reported in the paper; the rest are ours. "p99.9" is the 99.9th percentile. The paper measures tail latency, not averages (§2.2), and so do we.

### 8.1 Service SLOs

| SLI | Good event | SLO | Measured |
| --- | --- | --- | --- |
| Write availability | A `put` is acknowledged by W nodes within 500 ms. Hinted copies count | 99.99% | Live and in test runs |
| Read availability | A `get` returns a value, several versions, or "not found" after R answers, within 500 ms | 99.99% | Live and in test runs |
| Write latency | A successful `put` finishes within 300 ms | 99.9% *(paper §6.1)* | Live and in test runs |
| Read latency | A successful `get` finishes within 300 ms | 99.9% *(paper §6.1)* | Live and in test runs |
| Freshness | A `get` sent 1 second after an acknowledged `put` returns that version or a newer one | 99.9% | Test runs |
| Replica convergence | An acknowledged write reaches all N preference-list nodes within 5 minutes | 99.9% | Test runs |
| Durability | An acknowledged write is still readable at the end of the run, or was replaced by a version whose writer had seen it | 100%, apart from the cases accepted in §12 | Test runs |

- Invalid requests do not count. Several versions in an answer are expected behavior, not an error.
- Latency targets cover values up to 100 KB. Larger values are reported separately.
- **Why 99.99%:** the paper reports 99.9995% (§6.6), measured in production over a long period. In our one-hour test that would allow only 9 failures, too few to tell a real problem from chance. 99.99% allows 180.

### 8.2 Component targets

| Component | Responsibility | SLI | Target | A miss suggests |
| --- | --- | --- | --- | --- |
| Load balancer | Accept client HTTP requests, forward them to a healthy node (§2.4) | The availability and latency SLIs in §8.1 | See §8.1 | Start with the rows below |
| Request router / coordinator | Route requests, run quorum reads and writes | `get` and `put` latency measured at the coordinator | p99.9 ≤ 200 ms *(paper §6.1)* | Slow peers or slow storage |
| Gateway (membership) | Register nodes, assign tokens, notify donors, publish ring map (§2.5) | Time for a new ring version to reach every healthy node | ≤ 10 s *(the paper's limit for stale client maps, §6.4)* | Nodes using old maps |
| Partitioning (ring + virtual nodes) | Map keys to nodes | Share of nodes whose request load is more than 15% from the average | ≤ 20% of nodes, at any cluster size *(paper §6.2; see the note below)* | Popular keys or poor token placement |
| Replication | Keep N copies per key | Time tokens spend with fewer than N copies after a node is removed | ≤ 10 minutes at the tested size (§1) | Stuck or slow copying |
| Versioning and reconciliation | Vector clocks, syntactic merge | Share of reads that return exactly one version | ≥ 99.94% *(paper §6.3)* | Writers using old contexts, or a partition |
| Versioning and reconciliation | Vector clocks, syntactic merge | Share of writes whose clock has at most 10 pairs | ≥ 99.9% | Many restarts or conflicts (§4) |
| Hinted handoff | Hold and return data for down nodes | Time from a node's recovery until its hints are delivered | 99% within 60 s | Delivery is slowed down or stuck |
| Anti-entropy (Merkle trees) | Find and repair replica differences | Time since each token's replicas were last compared | ≤ 10 minutes for every token | Differences going unnoticed |
| Failure detection | Track which peers are down (§7) | Time for a node that is sending requests to a crashed peer to mark it as down | ≤ 1 s | Slow requests during failures |
| Storage engine | Memtable, flushing, compaction (§2.4) | Local read latency over the last 60 s | p99 ≤ 50 ms *(the paper's example threshold, §6.5)* | A busy disk or too much compaction |
| Client library | Send requests to the load balancer over HTTP, semantic merge | Share of "merge and save" calls that succeed, not counting failures of the application's own merge function | 99.99% | See write availability |
| Monitoring and control UI | See §9 | Age of the data shown | ≤ 30 s | Monitoring tools are down |

### 8.3 Alerts

- **Service SLOs measured live** alert on how fast failures use up the **error budget**, which is the share of requests allowed to fail (0.01% for availability and 0.1% for latency). An alert fires only while both of its windows are over the limit:

| Alert level | Failure rate, compared with the budget | Windows |
| --- | --- | --- |
| Fast | 14.4 times | 1 hour and 5 minutes |
| Slow | 6 times | 6 hours and 30 minutes |

- **Component targets** alert after being missed for **5 minutes**.
- An unreachable gateway and a failed checksum alert at once.
- Service SLOs measured only in test runs have no alert. The test report states whether they were met.

### 8.4 Measurement

- **Live:** the load balancer measures availability and latency, because applications may use the client library without telemetry. Requests that never reach the load balancer are therefore not counted.
- **Test runs:** the load generator measures the same SLIs as a client, so it also counts a load balancer that cannot be reached.
- **Freshness, convergence, and durability:** the load generator writes known keys across all tokens, reads them back after 1 second, asks each preference-list node directly within 5 minutes, and checks them all again at the end of the run.
- Percentiles come from combined histograms. They are never averaged across nodes.

**Sample client (ours).** A small command-line shopping cart shows how an application uses the store. It uses only the client library. One session can show a cart, add and remove items, and merge conflicting carts. It remembers its latest context, so two sessions open on the same cart can create a real conflict and then merge it. It is a demonstration, so it has no SLO.

**Note on load balance.** We simulated the token scheme in §2.5 up to 33 nodes with evenly spread requests and no failure domains, counting each node's primary and replica roles. At every size, on average at most about 5% of nodes were more than 15% from the average, and the busiest node carried about 1.17 times the average. An earlier design moved replicas only when Q doubled; at 30 nodes almost every node was out of balance and the busiest carried about 1.7 times the average. Primary tokens alone are less even, because they are picked at random: at 30 nodes about a third of nodes held a primary share more than 15% from the average. This affects write coordination (§12).

---

## 9. Monitoring and control UI

The paper lets an administrator add and remove nodes from a command line tool or browser (§4.8.1). It does not describe a console, so the details below are ours unless marked.

**What the console shows (Default):**

- Ring layout: each token's primary and replicas, and the current ring version
- Health of each node, and which nodes use an old ring version
- Request load per node compared with the average, with nodes more than 15% off highlighted *(paper §6.2)*
- p99.9 latency for `get` and `put`, and the share of successful requests
- Hints waiting for delivery, time since each token's last anti-entropy run, and token transfers in progress
- Share of reads returning more than one version
- Current N, R, and W, as read-only values

**How it knows a node's health.** Nodes notice failures only when they send requests (§7), so a quiet cluster would show a dead node as healthy. The gateway therefore pings every node once a second. This is for display only and never changes membership.

**What actions it allows (Default):**

- **Add a node** and **remove a node** *(paper §4.8.1)*. Both go through the gateway.
- **Run anti-entropy now** for a chosen token.
- A new node gets its own new data folder next to the gateway's, in the layout that the `cluster` command uses *(ours)*.
- N, R, and W **cannot** be changed from the console. They are set when the cluster is configured.

**Who can use it (Default):**

- There is no login, because the paper assumes a trusted environment without authentication or authorization (§2.1).
- To limit exposure, the console accepts connections only from the local machine unless configured otherwise.
- Every action, including a repair, asks for confirmation and is saved with its time in the membership history.

---

## 10. Observability

The paper does not name any tools, so these defaults are ours. They measure what the paper reports: tail latency, load balance, divergent versions, and background work (§6).

**OpenTelemetry (Default):** the load balancer, gateway, storage nodes, and client library all send metrics, logs, and traces to one OpenTelemetry Collector.

- *Metrics:* every SLI in §8, except those measured only in test runs.
- *Logs:* structured, with the node ID, ring version, and trace ID. Nodes log membership changes, peers going down or up, token transfers, and checksum failures. Values are never logged.
- *Traces:* every client request, as described below.

**Storing traces and logs (ours):** Prometheus and Grafana do not store traces, so **Jaeger** stores them and Grafana displays them. The Collector writes logs to a file.

**Prometheus (Default):** scrapes the Collector every **15 seconds**. Request and storage latencies are exported as histograms with bucket edges at 5, 10, 25, **50**, 100, 150, **200**, 250, **300**, 400, and **500** ms. The bold edges match limits in this spec, so those can be checked directly. The others make p99.9 estimates more precise.

**Tracing one request (Default):** the trace ID travels with the request over HTTP and TCP. A trace has one span for each step: load balancer → G → coordinator → each replica → storage engine. Spans record R or W, how many nodes answered, whether a substitute was used, and the number of versions returned. Read repair and hint delivery appear as linked spans. All requests are traced by default, and the sampling rate can be lowered for load tests.

**Grafana dashboards (Default):**

- *Cluster:* success rate, p99.9 latency, request rate, and load balance
- *Node:* storage latency, memtable size, flushes, compactions, and background work
- *Replication:* hints waiting, anti-entropy, token transfers, and multi-version reads
- *Gateway:* ring version, registrations, and time to publish a map

**Alerts (Default):** one alert for each service SLO measured live and for each component target, using the rules in §8.3, plus immediate alerts when the gateway is unreachable or a checksum fails.

**Console integration (Default):** the console (§9) reads its figures from Prometheus and the ring map from the gateway. It shows active alerts and links to the Grafana dashboards.

---

## 11. Testing

**Unit tests:**

- Hashing: every key maps to exactly one token, before and after Q doubles.
- Vector clocks: older, newer, and concurrent cases, and when an entry is continued or started. A merge of 20 conflicting versions leaves one version.
- Vector clocks, random runs: with stale contexts, crashes, and lost messages, no version is dropped unless the writer of a newer version had seen it.
- Merkle trees: equal data gives equal roots, and a difference is traced to the right key range.
- Storage engine: reads return the same result before and after a flush and a compaction, and concurrent versions are kept.
- Gateway: every token has one primary, no node holds two roles for a token, Q doubles at the 2nd, 3rd, 5th, and 9th node, and after every join replica counts differ by at most about one per node when no failure domains are set.

**Integration tests:**

- A node restarting with its saved ID: it keeps its tokens and replicas and receives the writes it missed.
- A node with an old ring map while the gateway is down: it gets the newer map from a peer and its request succeeds.
- An R below 1 or above N is rejected.
- Substitutes: with a preference-list node down, writes go to the next healthy node clockwise, and the hint is delivered when the node returns.
- Removing a running node and a lost node: every token returns to N copies, and no data is lost except in the accepted W = 1 crash case (§12).
- A `put` followed by a `get` through the load balancer.
- A node joining while the cluster is running, with all existing keys still readable afterwards.
- A cluster that already holds data growing from 1 to 3 nodes: every node ends up with every key, and no donor deletes a copy that is still needed.
- Marking a node as lost while it still answers is refused.
- Read repair bringing an out-of-date replica up to date.
- A write that reaches a donor after it copied the token, but before the new ring map is published, is on the new holder after the join.
- With no node reachable, a `put` returns "unavailable".

**Fault injection:**

- Crash a node, a donor, and a coordinator in the middle of an operation.
- Stop the gateway and check that reads and writes keep working.
- Add slow nodes, message loss, and network partitions.

**Consistency checks:**

- Two clients writing from the same context: both versions come back.
- A client writing with an out-of-date or empty context after another client has updated the key twice: both versions come back.
- No acknowledged write disappears, except in the accepted W = 1 crash case (§12).
- Deleted items reappearing only through the client's merge policy (§4).

**Load and latency tests (Default):** run at the tested size in §1 (30 nodes, N = 3, 1 million keys) at 500 requests per second for one hour, and check the results against the SLOs in §8. The load generator first stores all 1 million keys. Each `put` then uses the context from that key's latest `get` or `put`, as a real application would. The one-hour length, the mix, and the value size are ours.

- *Baseline:* half `get` and half `put`, 1 KB values, and evenly spread keys.
- *Freshness, convergence, and durability:* the checks in §8.4, made during the baseline run.
- *Popular keys:* the same load, with a few keys receiving most requests.
- *Large values:* values of up to 1 MB, at a lower request rate.
- *One node down:* stop one node during the run.
- *Membership change:* add a node and remove a node during the run.

Load balance is measured in the baseline run and again after the node is added, against its SLO (§8).

---

## 12. Devil's advocate review and open questions

Notes from converting the slides:

- *Merkle trees vs. hinted handoff:* see the note in §7.
- *Central gateway:* a deliberate departure from the paper's gossip-based membership (§2.5). It is a single point of failure for membership changes.
- *W = 1 with no write-ahead log:* a write can be acknowledged while it exists only in one node's memtable. If that node crashes before replicating it, the write is lost even though the client was told it succeeded. This is a known, accepted risk: whoever chooses W = 1 takes it on. A higher W avoids it (§2.4, §3).

**What could break?**

- **Losing acknowledged writes.** With W = 1, one crash can lose a write (above). A power failure that stops all of a token's nodes at once loses everything in their memtables, whatever W is. The paper reduces this risk by having one replica write straight to disk (§6.1) and notes that most services use W above 1, commonly (N, R, W) = (3, 2, 2) (§4.6, §6). We keep W = 1 and accept the risk.
- **Overloaded primaries.** We send every write to the token's primary. Amazon tried this and dropped it, because uneven load broke its latency targets; any of the top N nodes may coordinate instead (§5 of the paper). We keep the primary because it creates fewer conflicting versions. If the latency SLOs fail with popular keys, this is the first thing to change.
- **Uneven primary tokens.** Random stealing leaves some nodes with more primary tokens than others, so they coordinate more writes (see the note in §8). Replicas are evened out on every join; primary tokens are not.
- **Losing a substitute.** If a substitute dies before delivering its hints, anti-entropy copies the data from another replica. If no other replica has it, the write is lost.
- **Gateway outage during a node failure.** The cluster keeps running with fewer copies until the gateway returns and the node can be removed.

**What did we not consider at first?** These came from the paper, and each now has a default:

- Background work competing with client requests (§7)
- Failure domains (§7)
- Saving the ring map so the gateway can restart (§2.5)

**Remaining limits we accept:**

- Vector clocks are never shortened, so a key that often gets conflicts or restarts of its coordinator carries a growing clock (§4).
- A key with many large conflicting versions may take longer than 500 ms to read, so reads of it can fail until it is merged.
- Backups and archiving of the whole data set are not covered.
