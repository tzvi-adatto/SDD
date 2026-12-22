# Research: Dynamo-Style Distributed Key-Value Store

**Date**: 2026-12-15 | **Plan**: [plan.md](./plan.md)

The user chose Java, an HTTP endpoint, and left the data store to us. `design_spec.md` governs wherever it
already decides something.

## Technology decisions

### 1. Data store

- **Decision**: Build the memtable and sorted-file engine from design §2.4. Use no external database.
- **Rationale**: The design fixes behavior that ready-made stores do not offer directly: no write-ahead log,
  compaction that drops a version only when a vector clock proves it older, and scans by token range.
- **Alternatives considered**: RocksDB has a similar structure, but the vector-clock rules would need custom
  native extensions, and using it would replace a part of the design we are meant to build. Berkeley DB and
  MySQL, used in the paper (§5), do not match design §2.4.

### 2. Java version and build

- **Decision**: Java 25 and Maven.
- **Rationale**: Java 25 is a long-term support release. Its virtual threads let each request wait on several
  nodes in simple blocking code. JDK 25 and Maven 3.9 are already installed on the development machine.
- **Alternatives considered**: Java 21 also has virtual threads, but they can block a system thread inside
  `synchronized` code. Gradle would be another tool to install, with no benefit here.

### 3. HTTP

- **Decision**: The JDK's built-in HTTP server, with one virtual thread per request. The client library uses
  the JDK's HTTP client.
- **Rationale**: The API has two operations and a target of 500 requests per second. A framework adds little.
- **Alternatives considered**: Jetty or Javalin if load tests show the built-in server is the bottleneck;
  Spring Boot is far larger than needed.

### 4. Communication between nodes

- **Decision**: A small binary protocol over TCP, with one long-lived connection per pair of components and a
  request ID so that many requests can share it. See [node-protocol.md](./contracts/node-protocol.md).
- **Rationale**: Design §2.4 requires TCP. A single send and receive layer also gives us one place to add
  ring versions, trace IDs, and test faults such as delay, loss, and partitions.
- **Alternatives considered**: gRPC, which adds code generation and HTTP/2; Java serialization, which is
  fragile and unsafe.

### 5. How components run

- **Decision**: One program with commands for each role. `cluster` runs everything in one process with a
  thread group per node, as design §2.5 describes. Each role can also run as its own process.
- **Rationale**: One process makes a 30-node test practical on one machine. Separate processes let fault
  tests kill a real process and lose its memory.
- **Alternatives considered**: One container per node, which is heavier to run and slower to test.

### 6. Garbage collection

- **Decision**: The Z garbage collector.
- **Rationale**: A long pause looks like a dead node, because peers wait only 100 ms.
- **Alternatives considered**: The default G1 collector, whose pauses are usually short but less bounded.

### 7. Storing and comparing data

- **Decision**: Sort stored keys by their MD5 position and then by key. Give each token a Merkle tree with
  1,024 leaves, each covering an equal part of the token's range. Build trees by scanning when a comparison
  starts.
- **Rationale**: A token's data is then one continuous range, and doubling Q splits every range exactly in
  half. Scanning avoids extra work on every write.
- **Alternatives considered**: Updating trees on every write, which requires reading old versions first.

### 8. Reading from files

- **Decision**: A read merges the versions found in the memtable and in every file that may hold the key. Each
  file has a Bloom filter (a compact test for "definitely not here") and an index to skip most disk reads.
- **Rationale**: Concurrent versions of a key can be in different files, so stopping at the first match could
  miss one.
- **Alternatives considered**: Reading old versions on every write so that the newest file is complete, which
  makes writes slower. DU-12 later made the coordinator read the stored versions before each write anyway, to choose the
  clock entry. Only the coordinator pays this cost, not the other replicas, and the load runs measure it.

### 9. Monitoring tools

- **Decision**: OpenTelemetry Java SDK sending to an OpenTelemetry Collector, then Prometheus and Grafana, all
  in Docker Compose. Jaeger stores traces, which Grafana displays. Metrics leave each component every 5 seconds.
  See [telemetry.md](./contracts/telemetry.md).
- **Rationale**: The user asked for OpenTelemetry, Prometheus, and Grafana, and design §10 names them.
  Prometheus and Grafana do not store traces, so one more tool is needed. A 5-second export plus a 15-second scrape keeps console data
  under 30 seconds old.
- **Alternatives considered**: A single all-in-one Grafana image, which does not use Prometheus scraping as
  design §10 requires. Grafana Tempo could store traces instead of Jaeger, but it needs more setup. Exporting
  from each component straight to Prometheus would skip the Collector that design §10 requires.

### 10. Tests

- **Decision**: JUnit for all tests. Fault tests use a hook in the transport to delay, drop, or block messages,
  and also kill real processes. The load generator sends requests on a fixed schedule even when responses are
  slow.
- **Rationale**: A generator that waits for slow responses hides the delays we need to measure.
- **Alternatives considered**: General load tools such as k6, which cannot easily carry contexts from `get` to
  `put`.

## Design updates

Planning found eleven details that `design_spec.md` did not cover. All were approved on 2026-12-15 and added to
the design sections shown below.

| ID | Design | Gap | Rule |
|----|--------|-----|---------------|
| DU-1 | §7 | A coordinator may properly take longer than the 100 ms reply limit, so healthy nodes would be marked down | A node that is asked to coordinate replies "accepted" at once. The 100 ms limit applies to that reply, and the 500 ms timeout to the whole request |
| DU-2 | §2.3 | One join could replace two of a token's three copies, so an R = 2 read could reach only the two new nodes | One join gives each token at most one new holder. In simulation, load balance did not change |
| DU-3 | §2.5 | Writes that reach a donor after it streams a token, but before the new map is published, could be deleted | Donors and old replicas compare the token once more with its new holder after publication, then delete |
| DU-4 | §2.4, §2.5 | The design does not say how the load balancer knows the nodes | The gateway sends it the list of node addresses on every change. It saves the list to disk, so it can restart without the gateway |
| DU-5 | §2.5 | Only senders with an old ring map are covered | A receiver with an older map than the sender gets the newer map first, then handles the request. If it cannot get one, it uses its own |
| DU-6 | §9 | Nodes notice failures only when they send requests, so a quiet cluster would show a dead node as healthy | The gateway pings every node each second, for display only. This never changes membership |
| DU-7 | §7 | Merkle trees cannot limit hint delivery, because a substitute holds only some of a token's keys | The substitute first sends a short fingerprint of each version, then only the versions the node lacks |
| DU-8 | §10 | No tool is named for storing traces or logs | Jaeger stores traces, and the Collector writes logs to a file |
| DU-9 | §2.5 | A gateway that lost its disk looks the same as one starting for the first time | The administrator starts it with a "recover" option. It collects saved maps for 10 seconds and uses the newest |
| DU-10 | §3 | If no node can be reached, a write was definitely not stored, which differs from "outcome unknown" | Return a separate "unavailable" error. This adds one result to FR-004 |
| DU-11 | §10 | Four latency bucket edges are enough to check the limits but give poor p99.9 estimates | Keep 50, 200, 300, and 500 ms, and add 5, 10, 25, 100, 150, 250, and 400 ms |

DU-2 and DU-3 matter most, because without them a join could hide or lose acknowledged writes.

Two more were approved on 2026-12-17, after the client requirements were reviewed:

| ID | Design | Gap | Rule |
|----|--------|-----|------|
| DU-12 | §3, §4 | With one clock entry per node, a write from an old or empty context could look older than the stored version. It was dropped after the client was told it succeeded | The coordinator continues its entry only when the context holds its latest counter for the key. Otherwise it starts a new entry |
| DU-13 | §8 | No program showed an application using the store | Add a small command-line shopping cart built on the client library |

**DU-12 check**: in a simulation of one key with stale contexts, crashes, deleted hints, and lost messages, the old
rule wrongly dropped a write in all 8,000 random runs. The new rule did so in none.

**DU-12 alternatives considered**:

- *Give every write its own ID, separate from its context (dotted version vectors).* This works only if nodes always
  send all versions of a key together, or if contexts list extra IDs. Ours send single versions during repair.
- *Reject writes that have an old context.* This breaks the goal that the store is always writable.

Six more were approved on 2026-12-17, after `/speckit-analyze`:

| ID | Design | Gap | Rule |
|----|--------|-----|------|
| DU-14 | §4 | Dropping clock entries past 10 meant that a merge of more than 10 versions never finished, and that a key could stay in conflict after 10 restarts of its coordinator | Entries are never dropped. Clock size is measured |
| DU-15 | §2.3, §2.5 | With fewer than N nodes, a donor's copy is still needed, but donors were told to delete it | A donor that still has a role for the token keeps its copy |
| DU-16 | §2.5 | Running and lost nodes are removed differently, but the gateway could not tell which was which | The administrator says whether the node is lost. The gateway refuses if it still answers |
| DU-17 | §2.4 | Several large conflicting versions do not fit in one 8 MB message | Large messages are sent in several frames |
| DU-18 | §2.3, §2.5 | A postponed copy would have blocked publishing, retries had no interval, and joins could move replicas between existing nodes | The map may be published with a postponed copy missing, retries run every 60 seconds, and a join moves replicas only to the new node |
| DU-19 | §8 | The two authors had written different service targets | Combined: client-focused service targets and budget-based alerts from one, component targets and the 500 ms timeout from the other, and 99.99% success |

**DU-14 check**: in simulation with the 10-entry limit, 11 conflicting versions always left 2 after a merge, and 20 left
11, however often they were merged. Without the limit, 6,000 random runs wrongly dropped no write. *Alternative
considered*: keeping the limit and comparing only the entry that each version wrote itself. It let merges finish but
wrongly dropped a write in 35 of 6,000 runs.

**DU-18 check**: in 60 simulated clusters growing to 33 nodes, moving replicas only to the new node gave the same load
balance as moving them between any nodes.
