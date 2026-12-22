# Feature Specification: Dynamo-Style Distributed Key-Value Store

**Feature Branch**: `001-dynamo-kv-store`

**Created**: 2026-12-15

**Status**: Draft

**Input**: User description: "Build a Dynamo-style distributed key-value store as specified in design_spec.md. Use docs/dynamo-paper.pdf as background; where they differ, design_spec.md wins."

**Sources**: `design_spec.md` governs. A citation such as "design §4" points to its sections. This
document says what the system must do and how we will know it works; mechanisms and their reasons
stay in the design spec.

## Clarifications

### Session 2026-12-15

- Q: When a read returns several conflicting versions of a value, who decides how they are combined into
  one? → A: The application supplies a merge function. The client library calls it and includes one
  ready-made example that keeps every item from all versions of a set, such as a shopping cart.
- Q: When a read finds conflicting versions, should the client library merge them and save the result
  automatically? → A: No. `get` returns all concurrent versions, and the application calls a separate
  "merge and save" operation when it chooses. Versions that vector clocks prove to be older are dropped
  automatically, with no action by the application.
- Q: After a successful `put` or "merge and save", should the client get back a new context that it can use
  for its next update? → A: Yes. Both operations return the new context, so the application can update again
  without reading first.
- Q: Does a node that restarts after an outage keep its tokens? → A: Yes. Each node has a permanent ID, and
  registering again with that ID keeps its tokens and replicas.
- Q: How does a node with an old ring map update it while the gateway is down? → A: It gets the newer map
  from the node that reported the old one.
- Q: Which per-request R values are allowed? → A: 1 to N. Anything above the cluster default is a critical
  read.
- Q: Should the eleven design updates found during planning (DU-1 to DU-11 in research.md) be adopted? →
  A: Yes, all eleven. They are recorded in `design_spec.md`.
- Q: Should a new node take replicas when it joins? → A: Yes. Replicas are evened out on every join, not only
  when Q doubles.

### Session 2026-12-17

- Q: What happens when a client writes with an out-of-date or empty context to a key that already exists? → A:
  The write is kept as a concurrent version. The earlier clock rule could drop it after reporting success, so the
  rule was changed (DU-12 in research.md).
- Q: Is a program that uses the store part of the project? → A: Yes, one small sample client: a command-line
  shopping cart built on the client library (DU-13 in research.md).
- Q: The authors wrote two versions of the service targets. Which applies? → A: A combination (DU-19 in
  research.md). Service targets are set on what clients experience, success is 99.99%, and the request timeout
  stays at 500 ms.
- Q: Should the fixes from the consistency analysis (DU-14 to DU-18 in research.md) be adopted? → A: Yes. They
  are recorded in `design_spec.md`.

## User Scenarios & Testing *(mandatory)*

Three kinds of people use the system:

- **Application developer**: stores and reads data through `get` and `put`.
- **Administrator**: starts the cluster, adds and removes nodes, and runs repairs.
- **Operator**: watches the cluster's health and investigates problems. This may be the same person
  as the administrator.

### User Story 1 - Store and retrieve data (Priority: P1)

A developer saves a value under a key and reads it back from a running cluster, without knowing which
nodes hold it. To update the value, the developer passes back the context from their latest read or
successful write.

**Why this priority**: Nothing else has value until a cluster can store and return data. This is the
smallest useful product.

**Independent Test**: Start the gateway, a load balancer, and three nodes. Put, get, and update keys
through the load balancer, and confirm that all three nodes end up holding each key.

**Acceptance Scenarios**:

1. **Given** a running three-node cluster, **When** the developer puts a new key with an empty
   context and then gets it, **Then** the stored value comes back with a context.
2. **Given** an existing key, **When** the developer gets it and puts a new value with the returned
   context, **Then** once the update has spread (within 1 second without failures), a get returns only the new value.
3. **Given** a key that was never stored, **When** the developer gets it, **Then** the answer is
   "not found", which is distinguishable from an error.
4. **Given** a value over 1 MB, a key over 1 KB, or an empty key, **When** the developer puts it, **Then** the request
   is rejected with a clear error and nothing is stored.
5. **Given** a successful put and no failures, **When** 1 second has passed, **Then** all
   N nodes in the token's preference list hold it.
6. **Given** a successful put returned a new context, **When** the developer puts again with that context
   and no other client has written the key, **Then** the second value replaces the first without creating
   a conflict.

---

### User Story 2 - Keep working through failures (Priority: P2)

A developer's application keeps reading and writing while nodes crash, become slow, or lose contact
with each other. When nodes return, the cluster repairs itself without manual work.

**Why this priority**: Staying available during failures is the main reason to build this system
instead of a simpler store.

**Independent Test**: Run steady requests against a cluster, stop a node, and confirm that new
requests still succeed. Restart the node and confirm that it receives the writes it missed.

**Acceptance Scenarios**:

1. **Given** one node in a key's preference list is down, **When** the developer puts and gets the key,
   **Then** both succeed, and the next healthy node clockwise outside the preference list holds the
   down node's copy.
2. **Given** a substitute holds data for a down node, **When** that node recovers, **Then** it receives
   the data and the substitute then deletes its copy.
3. **Given** every node in a key's preference list is down but another node is up, **When** the
   developer puts the key, **Then** the write succeeds.
4. **Given** the cluster is split into two sides, **When** clients write the same key on both sides and
   the split heals, **Then** both versions are kept and returned for merging.
5. **Given** the gateway is stopped, **When** clients read and write, **Then** requests keep succeeding
   and only membership changes wait.
6. **Given** stored data fails its integrity check, **When** it is read, **Then** the damaged data is
   never returned and the node recovers a good copy from another node.
7. **Given** fewer than W acknowledgements arrive within 500 ms, **When** the write times out, **Then**
   the developer is told that the outcome is unknown, not that the write failed.
8. **Given** no node can be reached, **When** the developer puts a key, **Then** they are told that the
   cluster is unavailable and the write was not stored.

---

### User Story 3 - Resolve conflicting versions (Priority: P3)

When two clients update the same key at the same time, neither update is silently discarded. The
developer receives both versions, merges them, and writes the result back.

**Why this priority**: Accepting every write makes conflicts possible. Without this story, the
availability in User Story 2 could silently lose data.

**Independent Test**: Make two puts from the same context, confirm that a get returns both values,
write a merged value, and confirm that the next get returns only the merged value.

**Acceptance Scenarios**:

1. **Given** two clients hold the same context, **When** both put different values, **Then** a later get
   returns both versions with one context covering both.
2. **Given** a get returned several versions, **When** the developer puts a merged value with that
   context, **Then** the merged value replaces every version it covers.
3. **Given** one version is causally newer than another, **When** a get finds both, **Then** only the
   newer one is returned, without any action by the application.
4. **Given** one replica returned an old version during a get, **When** the answer has been sent,
   **Then** that replica is brought up to date without delaying the answer.
5. **Given** two conflicting shopping carts and the library's example merge function, **When** they are
   merged, **Then** the result contains every item found in either cart.
6. **Given** a get returned several concurrent versions, **When** the application does not ask for a merge,
   **Then** nothing is merged or saved, and later gets still return those versions.
7. **Given** a get returned several concurrent versions, **When** the application calls "merge and save",
   **Then** one merged value is stored that replaces all of them, and a new context is returned.
8. **Given** client A has updated a key twice since client B last read it, **When** client B puts with its old
   context, **Then** a later get returns both A's latest value and B's value.
9. **Given** two sample client sessions are open on the same cart, **When** each adds a different item without
   reloading, **Then** both see a conflict when they next show the cart, and a merge keeps both items.

---

### User Story 4 - Grow and shrink the cluster (Priority: P4)

An administrator adds nodes to increase capacity and removes nodes that are retired or permanently
lost, while applications keep running.

**Why this priority**: Scaling one node at a time is a core goal, but a fixed-size cluster is already
useful.

**Independent Test**: Load a running cluster with keys, add a node, then remove one, while sending
requests. Confirm that every key stays readable and every token returns to N copies.

**Acceptance Scenarios**:

1. **Given** a running cluster, **When** a node starts and registers, **Then** it receives its share of
   tokens and replicas, every key stays readable throughout, and no data moves between existing nodes.
2. **Given** a node giving up tokens fails during a join, **When** the retry also fails, **Then** a
   replica supplies the data instead and the join completes.
3. **Given** a running node, **When** the administrator removes it, **Then** it keeps serving until its
   copies exist elsewhere, and every token returns to N copies.
4. **Given** a permanently lost node, **When** the administrator removes it, **Then** a replica becomes
   primary for each affected token and the missing copies are rebuilt.
5. **Given** a node is only unreachable, **When** no administrator acts, **Then** its membership does not
   change, however long the outage lasts.
6. **Given** a write reaches a donor after it has copied the token but before the new ring map is published,
   **When** the join finishes, **Then** the new holder has that write.
7. **Given** a node restarts after an outage, **When** it registers again, **Then** it keeps its tokens and
   replicas and receives the writes it missed.
8. **Given** a cluster of one node that already holds data and N = 3, **When** two more nodes join, **Then** all three
   nodes hold every key.
9. **Given** a node that still answers, **When** the administrator tries to remove it as lost, **Then** the request is
   refused and nothing changes.

---

### User Story 5 - Request a stricter read (Priority: P5)

Before an irreversible action, a developer asks for a read that includes the latest acknowledged
write, accepting that it is slower and may fail.

**Why this priority**: It serves a smaller set of cases and builds on the normal read.

**Independent Test**: Make one replica out of date and confirm that a read with R = 3 returns the latest
value. Stop a replica and confirm that the same read fails instead of returning a weaker answer.

**Acceptance Scenarios**:

1. **Given** N = 3, W = 1, and all replicas healthy, **When** the developer reads with R = 3, **Then** the
   answer includes the latest write acknowledged by a node in the preference list.
2. **Given** one preference-list node is down, **When** the developer reads with R = 3, **Then** the read
   fails within 500 ms, even if a substitute holds data.
3. **Given** no R is supplied, **When** the developer reads, **Then** the cluster default (R = 2) applies.
4. **Given** N = 3, **When** the developer reads with R = 0 or R = 4, **Then** the request is rejected as
   invalid.

---

### User Story 6 - Watch and control the cluster (Priority: P6)

An operator sees the cluster's health in a console, follows a slow request through the system, and is
alerted when a target is missed. An administrator adds nodes, removes nodes, and starts repairs from
the same console.

**Why this priority**: The cluster can run without a console, but failures and tradeoffs are hard to
understand, demonstrate, or operate without one.

**Independent Test**: Stop a node and add a node while watching the console. Confirm that both changes
appear, and that one request's path can be followed from the load balancer to each replica.

**Acceptance Scenarios**:

1. **Given** the console is open, **When** a node goes down, **Then** the console shows it within
   30 seconds.
2. **Given** a completed request, **When** the operator opens its trace, **Then** each step, its duration,
   and any substitute used are visible.
3. **Given** a target is missed for as long as design §8.3 allows, **When** the operator checks alerts, **Then**
   an alert names that target.
4. **Given** the administrator chooses to add a node, remove a node, or repair a token, **When** they
   confirm, **Then** the action runs and is recorded with its time.

### Edge Cases

- **All of a token's nodes crash at once**: writes held only in memory are lost (accepted risk, design
  §12).
- **The only node to acknowledge a write crashes first**: with W = 1 the write can be lost (accepted
  risk, design §2.4).
- **A client retries after "outcome unknown"**: this may create a concurrent version, which is merged
  later (design §3). A get that shows the new value proves that the write was stored. A get that does not show it
  proves nothing, because the write may still spread.
- **A client writes with an out-of-date or empty context**: the write is kept as a concurrent version, never
  dropped as old (design §3).
- **No reachable node holds the key during a partition**: the client gets "not found" even if the other
  side has it (design §7). If the client then writes the key as new, both versions are kept as concurrent after the
  partition heals.
- **Too few nodes answer a read**: after 500 ms the read fails with an error (design §4).
- **The cluster has fewer than N nodes**: tokens have as many copies as the cluster allows, and missing
  copies are added as nodes join (design §2.3). With fewer than R nodes, writes succeed but reads fail, so a cluster
  with the default R = 2 needs at least two nodes to be read.
- **No node holding a token responds during a join**: the token stays where it is, the node joins with
  its other tokens, and the transfer is retried later (design §2.5).
- **A removed or failed donor returns with old data**: it syncs before deleting anything (design §2.5).
- **The gateway's disk is lost**: the newest ring map saved by any node is restored (design §2.5).
- **The merge function fails**: "merge and save" returns an error, nothing is stored, and the concurrent
  versions remain (follows from FR-015).
- **A new concurrent version arrives during "merge and save"**: the merged value does not replace it, and a
  later get returns both (design §3, §4). The application can merge again, with no limit on attempts. Each merge
  replaces every version it read, so versions do not pile up.
- **The client reads right after writing**: the get may return the previous value until the update has spread. A
  read with R = 3 avoids this when N = 3 and W = 1 (design §3, §5).
- **A node stops answering during a normal removal**: the removal waits until the node returns or the administrator
  marks it as lost (design §2.5).
- **A key has many large conflicting versions**: all are returned, but the read may exceed 500 ms and fail
  (design §12).
- **A write times out**: no new context is returned, so the application gets the key again before its next
  update (design §3).
- **A deleted item returns after a merge**: accepted, because merging favors keeping data (design §4). The
  application removes the item again with a new put.

## Requirements *(mandatory)*

### Functional Requirements

**Client operations**

- **FR-001**: Clients MUST be able to `get(key)`, receiving every version that could not be reconciled
  plus one context, and to `put(key, context, object)`. A successful `put` MUST return the new version's
  context (design §1, §3, §4).
- **FR-002**: Keys and values MUST be treated as uninterpreted bytes. A `put` with an empty key, a key
  over 1 KB, or a value over 1 MB MUST be rejected by
  the load balancer before anything is stored (design §1).
- **FR-003**: Clients MUST reach the cluster only through the load balancer, over HTTP, and MUST NOT need
  to know which nodes hold a key (design §2.4).
- **FR-004**: Responses MUST distinguish success, not found, invalid request, read failure, write outcome
  unknown, and unavailable. Unavailable means that no node could be reached and a write was definitely not
  stored (design §3, §4).
- **FR-005**: Reads and writes MUST each end with an answer or an error within a 500 ms timeout (design
  §3, §4).

**Placement and replication**

- **FR-006**: Every key MUST map to exactly one token, and every token MUST have one primary and N−1
  replicas on distinct nodes when the cluster has at least N nodes (design §2.2, §2.3).
- **FR-007**: N, W, and the default R MUST be configurable per cluster, with defaults of 3, 1, and 2
  (design §6).
- **FR-008**: Writes MUST be coordinated by the token's primary, then by one of its replicas if the
  primary is down, then by the first substitute if the whole preference list is down (design §2.4).
- **FR-009**: A write MUST be sent to the whole preference list and succeed once W nodes acknowledge it
  (design §3).

**Versions and conflicts**

- **FR-010**: Every version MUST carry a vector clock that the system uses to tell older, newer, and
  concurrent versions apart. A version MUST be dropped as older only
  if the writer of a newer version had seen it. A write with an out-of-date or empty context MUST be kept as a
  concurrent version (design §3).
- **FR-011**: Reads MUST automatically drop versions that vector clocks prove to be causally older, with
  no action by the application, and MUST return all concurrent versions.
  The cluster MUST NOT merge them itself (design §4).
- **FR-012**: A `put` using the context from a multi-version `get` MUST supersede every version that the
  context covers (design §4).
- **FR-013**: After answering a read, the system MUST send missing versions to replicas that returned
  out-of-date data (design §4).
- **FR-014**: Vector clock entries MUST NOT be dropped, however large the clock grows, and clock size MUST be measured
  (design §4, §8.2).
- **FR-015**: A client library MUST be provided that sends requests and offers a "merge and save"
  operation. The operation combines concurrent versions by calling a merge function supplied by the
  application, stores the result, and returns the new context. It MUST run only when the application
  calls it (design §4, §8).
- **FR-015a**: The client library MUST include one example merge function for sets, such as shopping carts,
  that keeps every item found in any version (design §4).
- **FR-015b**: A small command-line sample client MUST be provided that uses only the client library. It MUST let a
  user show a shopping cart, add and remove items, and merge conflicting carts, and it MUST tell the user what
  happened for every result in FR-004 (design §8).

**Stricter reads**

- **FR-016**: Clients MUST be able to set R from 1 to N for one `get`; other values MUST be rejected. A read
  whose R is above the cluster default is a critical read. It MUST count only answers from
  the token's N preference-list nodes and MUST fail if too few answer in time (design §5).

**Failure handling and repair**

- **FR-017**: Each node MUST decide for itself which peers are down, using a 100 ms reply limit, 3 missed
  replies in a row, and a ping every second until the peer returns. The load balancer MUST follow the
  same rules (design §7).
- **FR-018**: For each preference-list node that is down, the system MUST use as a substitute the next
  healthy node clockwise that is not already in the list or already chosen (design §2.3).
- **FR-019**: Substitutes MUST keep such data separately, marked with its intended node, deliver it after
  that node recovers, and delete it only after delivery is confirmed (design §7).
- **FR-020**: Replicas of every token MUST be compared at least every 10 minutes, and only ranges that
  differ MUST be transferred (design §7).
- **FR-021**: Stored data MUST be checked for corruption on every read. Corrupt data MUST NOT be returned
  and MUST be recovered from another node (design §7).
- **FR-022**: During a network partition, each side MUST keep accepting writes, and MUST keep answering
  default reads when at least R of its nodes are reachable (design §7).
- **FR-023**: Background work MUST slow down as a node's 99th percentile storage read time over the last 60 seconds
  approaches 50 ms (design §7).

**Local storage**

- **FR-024**: Each node MUST save its data to disk in the background without blocking reads or writes,
  and MUST reclaim space from superseded versions while keeping concurrent ones (design §2.4).
- **FR-025**: After a crash, a node MUST recover writes it held only in memory from the other replicas
  that have them (design §2.4).

**Membership**

- **FR-026**: One gateway MUST keep the official, versioned ring map, accept node registrations, and
  publish every change to all nodes. It MUST NOT be needed to serve reads and writes (design §2.5).
- **FR-027**: A joining node MUST receive about an equal share of tokens, chosen at random, and of replicas,
  taken from the nodes holding the most. A join MUST NOT move data between existing nodes. The number of tokens MUST double whenever the average would fall below 16 per node (design §2.5).
- **FR-028**: Old holders MUST keep a token's data until the new ring map is published and a final comparison
  shows that the new holder has everything. A donor that still has a role for the token MUST keep its copy (design
  §2.3, §2.5).
- **FR-028a**: One join MUST give each token at most one new holder (design §2.3).
- **FR-029**: If a donor fails twice during a transfer, the token's replicas MUST be tried in turn. If
  none can supply the data, the transfer MUST be retried every 60 seconds (design §2.5).
- **FR-029a**: A node MUST have a permanent ID. When it registers again after an outage with an ID in the ring
  map, it MUST keep its tokens and replicas (design §2.5).
- **FR-030**: Nodes MUST be removed only by an explicit administrator action, and removal MUST restore N
  copies of every affected token when at least N nodes remain. The administrator MUST say whether the node is lost,
  and the gateway MUST refuse that if the node still answers (design §2.5).
- **FR-031**: The gateway MUST recover the ring map after a restart, including when its own saved copy is
  lost (design §2.5).
- **FR-032**: A node using an old ring map MUST be told that it is out of date and MUST get the latest map
  before retrying, from the gateway or, if the gateway is down, from the node that reported it (design
  §2.5).
- **FR-033**: When nodes are labeled with failure domains, each token's copies MUST be placed in different
  domains where possible (design §7).

**Monitoring and control**

- **FR-034**: The console MUST show the items listed in design §9, including the ring, node health, load,
  latency, success rate, waiting hints, repairs, and transfers.
- **FR-035**: Administrators MUST be able to add a node, remove a node, and start a token repair from the
  console. Each action MUST ask for confirmation and be recorded (design §9).
- **FR-036**: The console MUST accept only local connections unless configured otherwise (design §9).
- **FR-037**: Every component MUST report metrics, logs, and traces as described in design §10, covering
  every indicator in design §8 that is measured live. Logs MUST NOT contain stored values.
- **FR-038**: An alert MUST be raised when a live target in design §8 is missed, using the rules in design §8.3,
  and immediately when the gateway is unreachable or data corruption is found (design §10).

**Documentation**

- **FR-039**: Every component, interface, and configuration parameter MUST be documented as constitution
  Principle I requires, including departures from the paper and accepted risks.

### Key Entities

- **Object version**: one value stored under a key, with the vector clock that places it in the key's
  history. A key may have several concurrent versions.
- **Context**: information returned by `get`, `put`, and "merge and save", and passed to the next `put`,
  identifying the versions being updated. Clients do not interpret it.
- **Vector clock**: a list of (entry ID, counter) pairs. An entry ID names the
  node that created the entry and is never reused.
- **Token**: one of Q equal ranges of the ring. It has one primary and N−1 replicas.
- **Preference list**: the primary and replicas of a token.
- **Node**: a storage member of the cluster, with an address and an optional failure domain.
- **Ring map**: the versioned record of every token's primary and replicas.
- **Hint**: data held by a substitute, marked with the node it is meant for.
- **Membership change**: a timestamped record of a node joining or being removed.

## Success Criteria *(mandatory)*

### Measurable Outcomes

Unless stated otherwise, these are measured with 30 nodes, N = 3, 1 million keys, and 500 requests per
second for one hour (design §1, §11).

- **SC-001**: 99.9% of reads and 99.9% of writes with values up to 100 KB finish within 300 ms, as seen by the client.
- **SC-002**: 99.99% of reads and 99.99% of writes succeed in the baseline run.
- **SC-003**: At least 99.94% of reads in the baseline run return exactly one version.
- **SC-004**: With one node stopped, clients can still read and write every key.
- **SC-005**: After a node recovers, 99% of the data held for it is delivered within 60 seconds.
- **SC-006**: In consistency tests, no acknowledged write disappears, apart from the accepted cases in
  design §12.
- **SC-007**: Every existing key stays readable while a node joins and while a running node is removed.
- **SC-008**: Every token has N copies again within 10 minutes of a node's removal.
- **SC-009**: In the baseline run and after a node joins, no more than 20% of nodes carry a load over 15% away from the average.
- **SC-010**: Stopping the gateway causes no read or write to fail while no membership change is in
  progress.
- **SC-011**: Operators see a node failure in the console within 30 seconds.
- **SC-012**: Someone new to the project can start a three-node cluster and complete a put, a get, and an
  update using only the project's documentation.
- **SC-013**: Using only the project's documentation, someone new to the project can create a conflict with two
  sample client sessions and merge it without losing an added item.
- **SC-014**: In the baseline run, 99.9% of reads sent 1 second after an acknowledged write return that write or a
  newer one.
- **SC-015**: In the baseline run, 99.9% of acknowledged writes are on all N preference-list nodes within 5 minutes.

## Assumptions

**Scope**

- This one specification covers the whole system. The user stories are ordered so that each can be
  delivered and demonstrated on its own.
- Out of scope (design §1, §12): multi-key operations, transactions, queries, strong consistency by
  default, security between nodes, a `delete` operation, nodes of different capacity, a replicated
  gateway, and backups.
- The cluster runs on a trusted network.
