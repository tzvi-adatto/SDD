# Tasks: Dynamo-Style Distributed Key-Value Store

**Input**: Design documents from `/specs/001-dynamo-kv-store/`, and `design_spec.md`

**Prerequisites**: [plan.md](./plan.md), [spec.md](./spec.md), [research.md](./research.md), [data-model.md](./data-model.md), [contracts/](./contracts/), [quickstart.md](./quickstart.md)

**Tests**: Included, because design §11 and the plan require unit, integration, fault, consistency, and load tests.

**Organization**: Tasks are grouped by user story. Stories build on each other in priority order (see [Dependencies](#dependencies--execution-order)).

## Format: `[ID] [P?] [Story] Description`

- **[P]**: Can run in parallel with the [P] tasks next to it (different files, no dependency between them)
- **[Story]**: The user story the task belongs to
- "design §N" means `design_spec.md`. `data-model.md Entity.field` points to the only definition of that field's rules

## Rules for every task

- A component task is complete only when its page in `docs/components/` says what it does, how it is used, its design section, its settings, and its known limits, and its public Java items have Javadoc (constitution Principle I, FR-039).
- If a task changes an interface, update its file in `specs/001-dynamo-kv-store/contracts/` in the same change.
- If the design turns out to be wrong or incomplete, stop and update `design_spec.md` first (constitution Principle II).
- Write a story's tests before its implementation, and check that they fail for the expected reason.

---

## Phase 1: Setup

**Purpose**: A build that compiles and monitoring tools that start

- [X] T001 Create the parent build in `pom.xml` with modules `client`, `sample-client`, `server`, and `system-tests`, Java 25, and pinned versions of Jackson, the OpenTelemetry Java SDK, JUnit, and HdrHistogram
- [X] T002 Create `client/pom.xml`, `sample-client/pom.xml` (depends only on `client`), `server/pom.xml`, and `system-tests/pom.xml` (depends on the other three, with the server's fault hook available to tests). `mvn test` runs unit tests, `mvn verify` adds integration and fault tests, and `mvn verify -Pload` adds load runs (depends on T001)
- [X] T003 [P] Create `.gitignore` covering `target/`, `data/`, and `ops/logs/`
- [X] T004 [P] Create the launcher script `bin/dynamo`, which runs the server program with the Z garbage collector (research.md decision 6)
- [ ] T005 [P] Create `ops/docker-compose.yml` with pinned versions of the OpenTelemetry Collector, Prometheus, Grafana, and Jaeger, using the ports and local-only access in contracts/telemetry.md "Monitoring tools" (DU-8) *(Written; not yet checked, because `ops/check.sh` needs Docker.)*
- [ ] T006 [P] Create `ops/otel-collector/config.yaml`, which sends metrics to Prometheus, traces to Jaeger, and logs to `ops/logs/dynamo.jsonl` *(Written; not yet checked, because `ops/check.sh` needs Docker.)*
- [ ] T007 [P] Create `ops/prometheus/prometheus.yml` with a 15-second scrape, plus an empty rule file `ops/prometheus/alerts.yml` and an empty rule test file `ops/prometheus/alerts_test.yml` *(Written; not yet checked, because `ops/check.sh` needs Docker.)*
- [ ] T008 [P] Create `ops/grafana/provisioning/datasources.yml`, `ops/grafana/provisioning/dashboards.yml`, and an empty dashboard `ops/grafana/dashboards/cluster.json` *(Written; not yet checked, because `ops/check.sh` needs Docker.)*
- [ ] T009 Create `ops/check.sh`, which checks the Collector and Prometheus settings and runs the alert rule tests (depends on T005, T006, T007) *(Written; not yet checked, because `ops/check.sh` needs Docker.)*

---

## Phase 2: Foundational

**Purpose**: Shared code that every story needs

**⚠️ CRITICAL**: No user story work can begin until this phase is complete

### Tests

- [X] T010 [P] Write `server/src/test/java/dynamo/versioning/VectorClockTest.java`: older, newer, and concurrent clocks; when an entry is continued and when a new one is started; clocks of more than 10 entries; and a merge of 20 concurrent versions leaving one (design §3, §4, DU-14)
- [X] T011 [P] Write `server/src/test/java/dynamo/versioning/VectorClockRandomTest.java`: random runs on one key with out-of-date and empty contexts, restarts, forgotten data, and lost messages. A version may be dropped only if the writer of a newer version had seen it (FR-010, DU-12)
- [X] T012 [P] Write `server/src/test/java/dynamo/versioning/VersionSetTest.java`: adding the same versions in any order gives the same set, and concurrent versions are kept
- [X] T013 [P] Write `server/src/test/java/dynamo/ring/RingMapTest.java`: every key maps to exactly one token before and after Q doubles, and every publishing rule rejects a bad map
- [X] T014 [P] Write `server/src/test/java/dynamo/net/FrameTest.java`: every message and error reply in contracts/node-protocol.md survives encoding and decoding, a body over 8 MB survives being split into several frames (DU-17), and unknown frames close the connection
- [X] T015 [P] Write `server/src/test/java/dynamo/config/SettingsTest.java`: defaults, command options overriding the file, and clear errors for unknown names and invalid values

### Implementation

- [X] T016 [P] Implement every setting in contracts/cli-and-config.md in `server/src/main/java/dynamo/config/Settings.java`, and document each setting's meaning, default, and tradeoff in `docs/components/config.md`
- [X] T017 [P] Implement `server/src/main/java/dynamo/versioning/ClockEntryId.java` and `server/src/main/java/dynamo/versioning/VectorClock.java` with the comparison rules, following `data-model.md VectorClock.entryId` and `data-model.md VectorClock.counter` (FR-010)
- [X] T018 Implement `server/src/main/java/dynamo/versioning/ObjectVersion.java` and `server/src/main/java/dynamo/versioning/VersionSet.java`, following `data-model.md ObjectVersion.clock`, `data-model.md ObjectVersion.value`, `data-model.md ObjectVersion.digest`, and the three VersionSet rules (FR-010; depends on T017)
- [X] T019 Implement `server/src/main/java/dynamo/versioning/ClockAdvancer.java`, which continues an entry or starts a new one, following the three steps in data-model.md "Incrementing". Its inputs are the context, the stored VersionSet, the node's ID and run number, and the first entry number it may still continue for the token. It never drops entries. Write `docs/components/versioning.md`, including both departures from the paper (FR-014, DU-12, DU-14; depends on T018)
- [X] T020 Implement the opaque context format in `server/src/main/java/dynamo/versioning/ContextCodec.java`, following data-model.md "Context" (depends on T017)
- [X] T021 Implement `server/src/main/java/dynamo/ring/RingPosition.java`, `server/src/main/java/dynamo/ring/Node.java`, `server/src/main/java/dynamo/ring/TokenAssignment.java`, and `server/src/main/java/dynamo/ring/RingMap.java` with the checks made before publishing, following data-model.md "Ring position and token", `data-model.md RingMap.clusterId`, `data-model.md RingMap.version`, `data-model.md RingMap.n`, `data-model.md RingMap.w`, `data-model.md RingMap.r`, `data-model.md RingMap.tokens`, `data-model.md RingMap.members`, `data-model.md Node.address`, and `data-model.md Node.failureDomain`. Write `docs/components/ring.md`
- [X] T022 Implement the frame, splitting of large bodies, message types, and error replies from contracts/node-protocol.md in `server/src/main/java/dynamo/net/Frame.java`, `server/src/main/java/dynamo/net/MessageType.java`, and `server/src/main/java/dynamo/net/ErrorCode.java` (DU-17; depends on T018, T021)
- [X] T023 Implement `server/src/main/java/dynamo/net/RpcServer.java` and `server/src/main/java/dynamo/net/RpcClient.java` with one shared connection per pair of components, request IDs, time left, the `ACCEPTED` reply, and the 100 ms reply limit (DU-1). Add `server/src/main/java/dynamo/net/FaultHook.java`, which lets tests delay, drop, or block messages. Write `docs/components/net.md` (depends on T022, T016)
- [X] T024 Implement `server/src/main/java/dynamo/obs/Telemetry.java` (one OpenTelemetry instance per component, export every 5 seconds, never blocking a request, and the histogram edges of DU-11), `server/src/main/java/dynamo/obs/Tracing.java` (trace context over HTTP and TCP), and `server/src/main/java/dynamo/obs/EventLog.java` (JSON logs without keys or values). Write `docs/components/telemetry.md` (depends on T016, T022)
- [X] T025 Implement the command parser, "ready" output, clean stop, and exit codes in `server/src/main/java/dynamo/cli/Main.java` (depends on T016)
- [X] T026 Create the test harness `system-tests/src/test/java/dynamo/TestCluster.java`, which starts a cluster in one process or as separate processes, gives tests access to the fault hook, and waits for a condition with a time limit. It runs the commands through `Main`, so it can start each component as soon as its command exists (depends on T025, T023)

**Checkpoint**: The T010 to T015 tests pass, and the monitoring tools start

---

## Phase 3: User Story 1 - Store and retrieve data (Priority: P1) 🎯 MVP

**Goal**: A developer puts, gets, and updates keys through the load balancer without knowing which nodes hold them.

**Independent Test**: Start the gateway, a load balancer, and three nodes. Put, get, and update keys, and confirm that all three nodes end up holding each key.

**Limit until Story 4**: Nodes must join before any data is stored, because joins do not copy data yet.

### Tests for User Story 1

- [X] T027 [P] [US1] Write `server/src/test/java/dynamo/storage/StorageEngineTest.java`: random operations give the same results as a simple in-memory model, before and after flushes and compactions, with concurrent versions kept and leftover files deleted at startup
- [X] T028 [P] [US1] Write `server/src/test/java/dynamo/gateway/planner/JoinPlannerTest.java`: one primary per token, no node with two roles for a token, Q doubling at the 2nd, 3rd, 5th, and 9th node, donors staying on as replicas while there are fewer than N nodes, and the same seed giving the same plan
- [X] T029 [P] [US1] Write `client/src/test/java/dynamo/client/DynamoClientTest.java`: each HTTP result maps to the right return value or exception in contracts/client-library.md, using a stub HTTP server that can also drop the connection, never answer, or send an unreadable answer; use from several threads; and no retries
- [X] T030 [P] [US1] Write `system-tests/src/test/java/dynamo/integration/HttpApiTest.java`: the `GET` and `PUT` contract in contracts/http-api.md, except `r` (Story 5) and the failure errors (Story 2). Include percent-encoded keys, an empty key, the size limits with nothing stored on rejection, and a damaged context
- [X] T031 [P] [US1] Write `system-tests/src/test/java/dynamo/integration/StoreAndRetrieveTest.java`: the six acceptance scenarios of User Story 1, and a one-node cluster that accepts writes but fails reads while R = 2

### Implementation for User Story 1

- [X] T032 [P] [US1] Implement the sorted in-memory map in `server/src/main/java/dynamo/storage/Memtable.java`, following data-model.md "Storage files"
- [X] T033 [P] [US1] Implement `server/src/main/java/dynamo/storage/SortedFile.java` (data blocks with CRC32C checksums, index, Bloom filter, footer) and `server/src/main/java/dynamo/storage/FileList.java` (replaced in one step), following data-model.md "Storage files"
- [X] T034 [US1] Implement `server/src/main/java/dynamo/storage/StorageEngine.java`: reads that merge versions from the memtable and all matching files, scans by token range, and background flushes that do not block writes (FR-024; depends on T032, T033)
- [X] T035 [US1] Implement size-tiered compaction in `server/src/main/java/dynamo/storage/Compactor.java`, dropping only versions that VersionSet drops. Write `docs/components/storage.md`, including the missing write-ahead log as an accepted risk (depends on T034)
- [X] T036 [P] [US1] Implement `server/src/main/java/dynamo/node/NodeIdentity.java`, which saves the node ID and run number to disk before the node accepts writes, following `data-model.md Node.nodeId` and `data-model.md Node.runNumber`
- [X] T037 [P] [US1] Implement `server/src/main/java/dynamo/node/TokenTenure.java`, which records for each token whether the node has held its data without a break, so that it can give ClockAdvancer the first entry number it may still continue. Both halves of a split token keep the record (design §3)
- [X] T038 [P] [US1] Implement `server/src/main/java/dynamo/gateway/planner/JoinPlanner.java` as a pure function: token doubling, random stealing, least-loaded replicas, and donors that stay on as replicas while there are fewer than N nodes (design §2.3, §2.5, FR-006, FR-027, DU-15)
- [X] T039 [P] [US1] Implement `server/src/main/java/dynamo/gateway/RingStore.java`, which saves the ring map and history to disk before anything is published, following `data-model.md MembershipChange.time`, `data-model.md MembershipChange.type`, `data-model.md MembershipChange.nodeId`, `data-model.md MembershipChange.token`, `data-model.md MembershipChange.ringVersion`, and `data-model.md MembershipChange.requestedBy`
- [X] T040 [US1] Implement `server/src/main/java/dynamo/gateway/Gateway.java`: `REGISTER`, `REGISTER_LB`, `GET_RING`, `PUSH_RING`, and `PUSH_NODES`, with N, W, and R fixed when the map is first created. Write `docs/components/gateway.md` (FR-007, FR-026; depends on T038, T039)
- [X] T041 [US1] Implement `server/src/main/java/dynamo/node/StorageNode.java`: startup, registration, saving the latest ring map to disk, `REPLICA_GET`, and `REPLICA_PUT`. Write `docs/components/storage-node.md` (depends on T035, T036, T037)
- [X] T042 [US1] Implement `server/src/main/java/dynamo/node/coordinator/PutCoordinator.java`: one write at a time per key, reading the key's stored versions, clock update, sending to the whole preference list, success after W acknowledgements, and `WRITE_OUTCOME_UNKNOWN` after 500 ms (FR-005, FR-009; depends on T041)
- [X] T043 [US1] Implement `server/src/main/java/dynamo/node/coordinator/GetCoordinator.java`: asks all N nodes, waits for R answers, combines them with VersionSet, and returns every concurrent version with one context (FR-001, FR-011, FR-012; depends on T041)
- [X] T044 [US1] Implement `server/src/main/java/dynamo/node/coordinator/RequestRouter.java`: handles `CLIENT_GET`, and passes `CLIENT_PUT` to the token's primary as `COORDINATE_PUT`. Write `docs/components/coordinator.md` (FR-008; depends on T042, T043)
- [X] T045 [US1] Implement the client API in `server/src/main/java/dynamo/lb/LoadBalancer.java`: size checks, base64 JSON, contexts, error codes, and forwarding to an arbitrary node from the gateway's list. Write `docs/components/load-balancer.md` (FR-002 to FR-004, DU-4; depends on T044, T040)
- [X] T046 [US1] Implement `DynamoClient` (`connect`, `get(key)`, `put`), `GetResult`, `Context`, and the exceptions in contracts/client-library.md in `client/src/main/java/dynamo/client/`. Write `docs/components/client-library.md`, including what the application should do after each result (FR-001; depends on T045)
- [X] T047 [US1] Add the `cluster`, `gateway`, `lb`, and `node` commands, with the data folders in contracts/cli-and-config.md, in `server/src/main/java/dynamo/cli/ClusterCommand.java`, `server/src/main/java/dynamo/cli/GatewayCommand.java`, `server/src/main/java/dynamo/cli/LbCommand.java`, and `server/src/main/java/dynamo/cli/NodeCommand.java` (depends on T045)
- [ ] T048 [US1] Add Story 1 telemetry: request, coordinator, storage, flush, compaction, clock size, and node request metrics in `server/src/main/java/dynamo/obs/RequestMetrics.java`; the spans in contracts/telemetry.md "Traces"; panels in `ops/grafana/dashboards/cluster.json` and `ops/grafana/dashboards/node.json`; and the alerts `RequestSuccessLow`, `RequestLatencyHigh`, `CoordinatorLatencyHigh`, `StorageReadSlow`, and `VectorClocksLarge`, using the rules in design §8.3 (DU-19), with rule tests in `ops/prometheus/alerts.yml` and `ops/prometheus/alerts_test.yml` (depends on T047) *(Written; not yet checked, because `ops/check.sh` needs Docker.)*
- [X] T049 [US1] Run steps 1 and 2 of `specs/001-dynamo-kv-store/quickstart.md`, and fix any difference from the expected results (depends on T046, T048)

**Checkpoint**: A three-node cluster stores, returns, and updates data. This is the MVP

---

## Phase 4: User Story 2 - Keep working through failures (Priority: P2)

**Goal**: Reads and writes keep succeeding while nodes crash, slow down, or lose contact, and the cluster repairs itself.

**Independent Test**: Run steady requests, stop a node, and confirm that new requests succeed. Restart it and confirm that it receives the writes it missed.

### Tests for User Story 2

- [ ] T050 [P] [US2] Write `server/src/test/java/dynamo/net/health/PeerHealthTest.java`: three missed replies in a row mark a peer down, any reply resets the count, and an answered ping marks it up
- [ ] T051 [P] [US2] Write `server/src/test/java/dynamo/ring/SubstituteWalkTest.java`: skipping down, listed, and already chosen nodes; several nodes down; and stopping after one turn
- [ ] T052 [P] [US2] Write `server/src/test/java/dynamo/node/repair/MerkleTreeTest.java`: equal data gives equal roots, and a difference is traced to the right key range
- [ ] T053 [P] [US2] Write `system-tests/src/test/java/dynamo/faults/NodeFailureTest.java`: User Story 2 scenarios 1 to 3, including hint delivery and a whole preference list being down
- [ ] T054 [P] [US2] Write `system-tests/src/test/java/dynamo/faults/PartitionTest.java`: scenario 4, with writes on both sides and "not found" when no reachable node holds the key, followed by a write that is kept as a concurrent version after the partition heals
- [ ] T055 [P] [US2] Write `system-tests/src/test/java/dynamo/faults/GatewayOutageTest.java`: scenario 5, gateway restart, `--recover` after losing its disk, and a node with an old map updating from a peer
- [ ] T056 [P] [US2] Write `system-tests/src/test/java/dynamo/faults/CorruptionTest.java`: scenario 6, with a damaged block never returned and a good copy recovered
- [ ] T057 [P] [US2] Write `system-tests/src/test/java/dynamo/faults/WriteOutcomeTest.java`: scenarios 7 and 8, telling "outcome unknown" apart from "unavailable", the HTTP error codes for both and for `READ_FAILED`, and a coordinator crash in the middle of a write
- [ ] T058 [P] [US2] Write `system-tests/src/test/java/dynamo/faults/NodeRestartTest.java`: a node killed and restarted keeps its ID, tokens, and replicas, gets missed writes, and recovers writes it held only in memory (FR-025, FR-029a)

### Implementation for User Story 2

- [ ] T059 [P] [US2] Implement `server/src/main/java/dynamo/net/health/PeerHealth.java`, following data-model.md "PeerHealth". Write `docs/components/failure-detection.md` (FR-017)
- [ ] T060 [P] [US2] Implement the clockwise walk in `server/src/main/java/dynamo/ring/SubstituteWalk.java` (design §2.3, FR-018)
- [ ] T061 [P] [US2] Implement `server/src/main/java/dynamo/node/handoff/HintStore.java` with a separate engine for each target, following `data-model.md Hint.targetNodeId`, `data-model.md Hint.key`, and `data-model.md Hint.version`
- [ ] T062 [P] [US2] Implement `server/src/main/java/dynamo/node/repair/MerkleTree.java`, following data-model.md "MerkleTree"
- [ ] T063 [P] [US2] Implement `server/src/main/java/dynamo/node/throttle/BackgroundThrottle.java`, which slows background work as the 99th percentile storage read time nears 50 ms, and use it in `server/src/main/java/dynamo/storage/Compactor.java`. Write `docs/components/background-work.md` (FR-023)
- [ ] T064 [US2] Add failures to `server/src/main/java/dynamo/node/coordinator/RequestRouter.java`, `server/src/main/java/dynamo/node/coordinator/PutCoordinator.java`, and `server/src/main/java/dynamo/node/coordinator/GetCoordinator.java`: the order primary, replica, first substitute; one substitute for each down node; hinted writes; and reads that include hints. A substitute that coordinates always starts a new clock entry (FR-008, FR-018, FR-022; depends on T059, T060, T061)
- [ ] T065 [US2] Add peer health, a node list saved to disk, and `UNAVAILABLE` to `server/src/main/java/dynamo/lb/LoadBalancer.java` (FR-004, FR-017, DU-4, DU-10; depends on T059)
- [ ] T066 [US2] Implement `server/src/main/java/dynamo/node/handoff/HintDelivery.java`: checks every 10 seconds, offers fingerprints first, and deletes a hint only after the target confirms it. Write `docs/components/hinted-handoff.md` (FR-019, DU-7; depends on T061, T059, T063)
- [ ] T067 [US2] Implement `server/src/main/java/dynamo/node/repair/AntiEntropy.java`: compares every token's replicas at least every 10 minutes and after a restart, and transfers only what differs. Write `docs/components/anti-entropy.md` (FR-020, FR-025; depends on T062, T059, T063)
- [ ] T068 [US2] Implement `server/src/main/java/dynamo/node/repair/CorruptionRecovery.java`: damaged data is not returned, the token's record in TokenTenure is marked as broken, and the range is copied from other nodes (FR-021; depends on T067)
- [ ] T069 [US2] Implement `server/src/main/java/dynamo/node/RingKeeper.java`: `STALE_RING` replies, and updates when either the sender or the receiver has the older map, from the gateway or from the peer. Add this to `docs/components/storage-node.md` (FR-032, DU-5; depends on T064)
- [ ] T070 [US2] Handle registration with a known ID in `server/src/main/java/dynamo/gateway/Gateway.java` and starting from a saved map while the gateway is down in `server/src/main/java/dynamo/node/StorageNode.java`. Roles are kept, and an address change publishes a new version (FR-029a; depends on T069)
- [ ] T071 [US2] Add loading the saved map after a restart and the `--recover` option to `server/src/main/java/dynamo/gateway/RingStore.java` and `server/src/main/java/dynamo/cli/GatewayCommand.java` (FR-031, DU-9; depends on T070)
- [ ] T072 [US2] Add Story 2 telemetry: hint, repair age, peer, gateway reachability, and corruption metrics in `server/src/main/java/dynamo/obs/RepairMetrics.java`; the events `peer.down`, `peer.up`, and `storage.corruption`; linked `handoff.deliver` traces; `ops/grafana/dashboards/replication.json`; and the alerts `HintDeliverySlow`, `RepairOverdue`, `FailureDetectionSlow`, `GatewayUnreachable`, and `StorageCorruption` with rule tests in `ops/prometheus/alerts.yml` and `ops/prometheus/alerts_test.yml` (depends on T066, T068, T071, T065)
- [ ] T073 [US2] Run step 5 of `specs/001-dynamo-kv-store/quickstart.md` with separate processes, except its `?r=3` check, which needs Story 5, and fix any difference (depends on T072)

**Checkpoint**: With one node stopped, every key can still be read and written

---

## Phase 5: User Story 3 - Resolve conflicting versions (Priority: P3)

**Goal**: No concurrent update is silently discarded. The application receives every version, merges them, and saves the result.

**Independent Test**: Make two puts from the same context, confirm that a get returns both, save a merged value, and confirm that the next get returns only that.

### Tests for User Story 3

- [ ] T074 [P] [US3] Write `system-tests/src/test/java/dynamo/integration/ConflictTest.java`: User Story 3 scenarios 1 to 3 and 6 to 8, including an out-of-date and an empty context after another client has updated the key twice
- [ ] T075 [P] [US3] Write `system-tests/src/test/java/dynamo/integration/ReadRepairTest.java`: scenario 4, with the out-of-date replica fixed after the answer is sent
- [ ] T076 [P] [US3] Write `client/src/test/java/dynamo/client/MergeAndSaveTest.java` and `client/src/test/java/dynamo/client/SetMergeTest.java`: scenario 5, a merge function that fails or returns null, a single version, and a new version arriving during the merge
- [ ] T077 [P] [US3] Write `sample-client/src/test/java/dynamo/sample/CartSessionTest.java`: every command and every result message in contracts/sample-client.md
- [ ] T078 [P] [US3] Write `system-tests/src/test/java/dynamo/integration/SampleClientTest.java`: scenario 9, with two sessions creating a conflict and merging it

### Implementation for User Story 3

- [ ] T079 [P] [US3] Implement `server/src/main/java/dynamo/node/coordinator/ReadRepair.java`, and start it from `server/src/main/java/dynamo/node/coordinator/GetCoordinator.java` after the answer is sent (FR-013)
- [ ] T080 [P] [US3] Add `MergeFunction`, `mergeAndSave`, and `MergeFailedException` in `client/src/main/java/dynamo/client/`, with optional spans and the `dynamo.client.merges` counter (FR-015)
- [ ] T081 [P] [US3] Implement `client/src/main/java/dynamo/client/SetMerge.java` (FR-015a)
- [ ] T082 [US3] Implement the session rules in `sample-client/src/main/java/dynamo/sample/CartSession.java`: `add` and `remove` use the remembered context and are refused during a known conflict or after an unknown outcome (FR-015b; depends on T080, T081)
- [ ] T083 [US3] Implement `sample-client/src/main/java/dynamo/sample/CartMain.java` and the launcher `bin/dynamo-cart`. Write `docs/components/sample-client.md` (FR-015b, DU-13; depends on T082)
- [ ] T084 [US3] Add Story 3 telemetry: the versions-per-read metric in `server/src/main/java/dynamo/obs/RequestMetrics.java`, linked `repair.read` traces, panels for versions per read and clock size in `ops/grafana/dashboards/replication.json`, and the alerts `VersionConflictsHigh` and `MergeFailuresHigh` with rule tests in `ops/prometheus/alerts.yml` and `ops/prometheus/alerts_test.yml` (depends on T079, T080)
- [ ] T085 [US3] Run step 3 of `specs/001-dynamo-kv-store/quickstart.md`, including the two-terminal cart, and fix any difference (depends on T083, T084)

**Checkpoint**: Two cart sessions can create a conflict and merge it without losing an added item

---

## Phase 6: User Story 4 - Grow and shrink the cluster (Priority: P4)

**Goal**: Nodes join and leave while applications keep running, and every token returns to N copies.

**Independent Test**: Load a running cluster, add a node, then remove one, while sending requests. Every key stays readable and every token returns to N copies.

**Note**: The console arrives in Story 6. Until then, tests remove nodes by sending the `REMOVE_NODE` message to the gateway.

### Tests for User Story 4

- [ ] T086 [P] [US4] Write `server/src/test/java/dynamo/gateway/planner/RebalanceTest.java`: no replica moving between existing nodes, at most one new holder per token in each join, replica counts within about one per node, and load balance up to 33 nodes as described in design §8
- [ ] T087 [P] [US4] Write `server/src/test/java/dynamo/gateway/planner/FailureDomainTest.java`: copies in different domains where possible, and no effect without labels
- [ ] T088 [P] [US4] Write `server/src/test/java/dynamo/gateway/planner/RemovalPlannerTest.java`: a replica promoted for each lost primary, N copies planned when enough nodes remain, and Q never shrinking
- [ ] T089 [P] [US4] Write `system-tests/src/test/java/dynamo/integration/JoinTest.java`: User Story 4 scenarios 1, 6, and 8, with every key readable throughout, a write arriving between the copy and publication, and growth from one node to three with data already stored. Scenario 7 is covered by T058
- [ ] T090 [P] [US4] Write `system-tests/src/test/java/dynamo/faults/DonorFailureTest.java`: scenario 2, a map published with a postponed copy and the copy made on a later retry, and a returning donor that syncs before deleting
- [ ] T091 [P] [US4] Write `system-tests/src/test/java/dynamo/integration/RemovalTest.java`: scenarios 3 to 5 and 9, a node that stops answering during a normal removal, and a removed node that returns as a new node

### Implementation for User Story 4

- [ ] T092 [US4] Add replica rebalancing, which moves replicas only to the new node, and the rule of one new holder per token to `server/src/main/java/dynamo/gateway/planner/JoinPlanner.java` (FR-027, FR-028a, DU-2, DU-18)
- [ ] T093 [US4] Add failure domains to `server/src/main/java/dynamo/gateway/planner/JoinPlanner.java`, and the `--failure-domain` option to `server/src/main/java/dynamo/cli/NodeCommand.java` (FR-033; depends on T092)
- [ ] T094 [US4] Implement `server/src/main/java/dynamo/gateway/planner/RemovalPlanner.java` for running and lost nodes. Write `docs/components/planner.md` (FR-030; depends on T093)
- [ ] T095 [P] [US4] Implement `server/src/main/java/dynamo/gateway/TokenTransfer.java` with its state changes, following `data-model.md TokenTransfer.token`, `data-model.md TokenTransfer.role`, `data-model.md TokenTransfer.from`, `data-model.md TokenTransfer.to`, `data-model.md TokenTransfer.attempt`, and `data-model.md TokenTransfer.state`
- [ ] T096 [P] [US4] Implement `server/src/main/java/dynamo/node/transfer/TransferSource.java` and `server/src/main/java/dynamo/node/transfer/TransferTarget.java` for `START_TRANSFER` and `TRANSFER_CHUNK`, using the background throttle
- [ ] T097 [US4] Implement `server/src/main/java/dynamo/node/transfer/FinalSync.java`: old holders compare the token once more after publication, then delete it and mark its record in TokenTenure as broken. A node that still has a role for the token deletes nothing (DU-15). It also covers failed donors and removed nodes that return. Write `docs/components/token-transfer.md` (FR-028, DU-3; depends on T096)
- [ ] T098 [US4] Implement `server/src/main/java/dynamo/gateway/MembershipChanges.java`: runs one join or removal at a time, retries the donor once, then tries each other holder, postpones a token that no holder can supply and retries it every 60 seconds, and publishes the map. Use it for joins in `server/src/main/java/dynamo/gateway/Gateway.java` (FR-029, FR-030, DU-18; depends on T094, T095, T097)
- [ ] T099 [US4] Handle `REMOVE_NODE` in `server/src/main/java/dynamo/gateway/Gateway.java`, following the membership states in data-model.md "Node": a normal removal waits for the node, and a removal as lost first sends one `PING` and is refused if it is answered (DU-16). Send hints held for a removed node to the token's current primary in `server/src/main/java/dynamo/node/handoff/HintDelivery.java` (depends on T098)
- [ ] T100 [US4] Add Story 4 telemetry: ring, transfer, and replication metrics in `server/src/main/java/dynamo/obs/MembershipMetrics.java`; the events `membership.changed` and `transfer.*`; `ops/grafana/dashboards/gateway.json`; and the alerts `RingPublishSlow`, `LoadUnbalanced`, and `ReplicationDegraded` with rule tests in `ops/prometheus/alerts.yml` and `ops/prometheus/alerts_test.yml` (depends on T099)
- [ ] T101 [US4] Run the join in step 6 of `specs/001-dynamo-kv-store/quickstart.md` while repeating gets, remove a node with `REMOVE_NODE`, and remove the "Limit until Story 4" wording from `docs/components/gateway.md` if it is there (depends on T100)

**Checkpoint**: Nodes can join and leave a cluster that holds data

---

## Phase 7: User Story 5 - Request a stricter read (Priority: P5)

**Goal**: A developer can ask for a read that includes the latest acknowledged write, accepting that it may fail.

**Independent Test**: Make one replica out of date and confirm that a read with R = 3 returns the latest value. Stop a replica and confirm that the same read fails.

### Tests for User Story 5

- [ ] T102 [P] [US5] Write `system-tests/src/test/java/dynamo/integration/StrictReadTest.java`: the four acceptance scenarios of User Story 5, including a failure within 500 ms while a substitute holds data
- [ ] T103 [P] [US5] Add tests for `get(key, r)` and `ReadFailedException` to `client/src/test/java/dynamo/client/DynamoClientTest.java`

### Implementation for User Story 5

- [ ] T104 [US5] Add critical reads to `server/src/main/java/dynamo/node/coordinator/GetCoordinator.java`: R above the cluster default counts only preference-list nodes and never hints (FR-016)
- [ ] T105 [US5] Add the `r` query value and its check from 1 to N to `server/src/main/java/dynamo/lb/LoadBalancer.java` and `server/src/main/java/dynamo/node/coordinator/RequestRouter.java` (depends on T104)
- [ ] T106 [US5] Add `get(byte[] key, int r)` to `client/src/main/java/dynamo/client/DynamoClient.java`. Describe the remaining gap in design §5 in `docs/components/client-library.md` (depends on T105)
- [ ] T107 [US5] Run step 4 and the `?r=3` check in step 5 of `specs/001-dynamo-kv-store/quickstart.md`, and fix any difference (depends on T106)

**Checkpoint**: A stricter read returns the latest acknowledged write or fails

---

## Phase 8: User Story 6 - Watch and control the cluster (Priority: P6)

**Goal**: An operator sees the cluster's health, follows a request, and gets alerts. An administrator adds nodes, removes nodes, and starts repairs from the console.

**Independent Test**: Stop a node and add a node while watching the console. Both changes appear, and one request can be followed from the load balancer to each replica.

### Tests for User Story 6

- [ ] T108 [P] [US6] Write `system-tests/src/test/java/dynamo/integration/ConsoleApiTest.java`: every console request in contracts/http-api.md, the confirmation header, removing a running node and a lost one, repairs in the history, local-only access, and behavior while the gateway is down
- [ ] T109 [P] [US6] Write `system-tests/src/test/java/dynamo/integration/TelemetryTest.java`: a request's trace has every step in contracts/telemetry.md, every metric is reported, no key or value appears in any output, and requests succeed while the Collector is down

### Implementation for User Story 6

- [ ] T110 [US6] Ping every node once a second and answer `GET_STATUS` in `server/src/main/java/dynamo/gateway/ClusterStatus.java`, without ever changing membership (DU-6)
- [ ] T111 [US6] Handle `ADD_NODE` (a new process with a new data folder) and `REPAIR_TOKEN` in `server/src/main/java/dynamo/gateway/ConsoleActions.java`, and record every action, including repairs, in the membership history (FR-035; depends on T110)
- [ ] T112 [P] [US6] Implement `server/src/main/java/dynamo/console/PrometheusReader.java`, which reads figures and active alerts and reports the age of the data
- [ ] T113 [US6] Implement the console API in `server/src/main/java/dynamo/console/ConsoleServer.java` and the `console` command in `server/src/main/java/dynamo/cli/ConsoleCommand.java`, and start it from `server/src/main/java/dynamo/cli/ClusterCommand.java` (FR-035, FR-036; depends on T111, T112)
- [ ] T114 [US6] Create the page in `server/src/main/resources/console/index.html`, `server/src/main/resources/console/console.js`, and `server/src/main/resources/console/console.css`. It shows every item in design §9, asks for confirmation before each action, asks whether a node being removed is lost, and links to Grafana. Write `docs/components/console.md` (FR-034; depends on T113)
- [ ] T115 [US6] Add the `ConsoleDataOld` alert and its test to `ops/prometheus/alerts.yml` and `ops/prometheus/alerts_test.yml`, complete the panels in `ops/grafana/dashboards/`, and check that every target in design §8 that is measured live has a metric, a panel, and a tested alert (FR-037, FR-038; depends on T114)
- [ ] T116 [US6] Run steps 6 and 7 of `specs/001-dynamo-kv-store/quickstart.md`, check that a node failure shows within 30 seconds (SC-011), and fix any difference (depends on T115)

**Checkpoint**: A node failure appears in the console within 30 seconds, and actions work from the console

---

## Phase 9: Polish & Cross-Cutting Concerns

- [ ] T117 [P] Write `system-tests/src/test/java/dynamo/faults/ConsistencyTest.java`: random clients, contexts, crashes, slow nodes, message loss, and membership changes. No acknowledged write may disappear except in the cases accepted in design §12 (SC-006)
- [ ] T118 [P] Implement the load generator in `system-tests/src/test/java/dynamo/load/LoadGenerator.java`. It stores all 1 million keys first, uses each key's latest context for every `put`, sends requests on a fixed schedule, and records every failure with its trace ID. It also makes the freshness, convergence, and durability checks in design §8.4 (research.md decision 10)
- [ ] T119 Write the baseline, popular-keys, large-values, one-node-down, and membership-change runs in `system-tests/src/test/java/dynamo/load/LoadRuns.java`, with a report in `system-tests/target/load-report/` that includes machine load, coordinator latency, and clock size (SC-001 to SC-005, SC-007 to SC-010, SC-014, SC-015; depends on T118)
- [ ] T120 Run `mvn verify -Pload` on an idle machine, record the results in `docs/load-results.md`, and fix or report every missed target (depends on T119, T117)
- [ ] T121 [P] Add a "Run a cluster" section, the new folders, and the sample client to `README.md`
- [ ] T122 Review `docs/components/` and the Javadoc against FR-039 and constitution Principle I, including departures from the paper and accepted risks, and fix any gaps (depends on T121)
- [ ] T123 Ask someone new to the project to start a cluster, do a put, a get, and an update, and merge a conflict with two cart sessions, using only `README.md` and the pages it links to. Fix what stopped them (SC-012, SC-013; depends on T122)
- [ ] T124 Run step 8 of `specs/001-dynamo-kv-store/quickstart.md` (`mvn test`, `mvn verify`, and `ops/check.sh`) from a clean checkout (depends on T120, T122)

---

## Dependencies & Execution Order

### Phases

```text
Setup → Foundational → US1 → US2 → US3 ─┐
                              ├→ US4 ───┼→ US6 → Polish
                              └→ US5 ───┘
```

- **US1** needs only the foundation.
- **US2** adds failure handling to US1's coordinator, load balancer, and gateway.
- **US3** needs US1. Its random-failure coverage is stronger after US2, so US2 comes first.
- **US4** needs US2, because transfers use Merkle comparison, peer health, hints, and the background limit.
- **US5** needs US2, because a critical read must ignore hints.
- **US6** needs US2 to US4, because the console shows hints, repairs, conflicts, and transfers.
- Each story can be tested and demonstrated on its own once the stories before it are done.

### Within a story

- Tests come first, then the implementation in the listed order, then telemetry, then the quickstart check.
- Tasks that edit the same file are never both marked [P] in the same group.

### After US2, with two people

US3, US4, and US5 can overlap, with care in two shared places: `GetCoordinator.java` (T079 and T104) and `ops/prometheus/alerts.yml` (T084 and T100).

## Parallel Examples

| Phase | Can run at the same time |
|-------|--------------------------|
| Setup | T003 to T008, after T002 |
| Foundational | Tests T010 to T015; then T016 and T017 |
| US1 | Tests T027 to T031; then T032 and T033; then T036 to T039 |
| US2 | Tests T050 to T058; then T059 to T063 |
| US3 | Tests T074 to T078; then T079 to T081 |
| US4 | Tests T086 to T091; then T095 and T096 |
| US5 | Tests T102 and T103 |
| US6 | Tests T108 and T109; T112 alongside T110 and T111 |
| Polish | T117 and T118 |

## Implementation Strategy

1. **MVP**: Finish Setup, Foundational, and US1 (T001 to T049). Stop and demonstrate put, get, and update.
2. **Availability**: Add US2, and demonstrate requests succeeding while a node is down.
3. **Conflicts**: Add US3, and demonstrate the two-terminal shopping cart.
4. **Growth, stricter reads, and monitoring**: Add US4, US5, and US6, in that order for one person.
5. **Proof**: Run the load and consistency tests in Polish before calling the project done.

Commit after each task or small group of tasks, and stop at each checkpoint to test the story.
