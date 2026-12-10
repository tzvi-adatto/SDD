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

- Each key is replicated on the N successor nodes in its **preference list**.
- N is configurable per instance.

### 2.4 Request routing



**Server-driven (load balancer).** The load balancer sends the request to an arbitrary node G. This choice does not use the key's hash. G hashes the key to find the preference list.
    - Read: G coordinates the read itself.
    - Write: G hands the write to a member of the preference list (e.g., B, C, or D) to coordinate.

**To fill:**

- Which routing option(s) we implement
- How nodes and clients learn ring membership and token ownership
- Local storage engine per node
- Number of virtual nodes per physical node and how tokens are assigned
- Architecture diagram (export as .jpg and .xml)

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
- Durability risk of W = 1 (see §12)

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
| Virtual nodes per host | **To fill** | |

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
- Membership: gossip protocol, how a node joins or leaves
- Permanent node loss: re-replication and rebalancing
- Coordinator crash in the middle of a read or write
- Network partitions: behavior on each side, and what happens when they heal
- Rack or data center failure: replica placement across failure domains
- Disk or data corruption

---

## 8. Components, SLIs and SLOs

Component names come from the mechanisms covered above. Add any that are missing.

| Component | Responsibility | SLIs | SLOs |
| --- | --- | --- | --- |
| Request router / coordinator | Route requests, run quorum reads and writes | | |
| Partitioning (ring + virtual nodes) | Map keys to nodes | | |
| Replication | Keep N copies per key | | |
| Versioning and reconciliation | Vector clocks, syntactic merge | | |
| Hinted handoff | Hold and return data for down nodes | | |
| Anti-entropy (Merkle trees) | Find and repair replica differences | | |
| Client library | Partition-aware routing, semantic merge | | |
| Monitoring and control UI | See §9 | | |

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

**To fill:**

- What could break? (e.g., W = 1 and the only acknowledging node dies before replicating)
- What did we not consider?