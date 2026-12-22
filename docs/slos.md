# Service Level Objectives

The SLOs are defined in `design_spec.md` §8. This page shows where each one is measured, which alert watches it, and
whether that is built yet. Metric names are listed in [contracts/telemetry.md](../specs/001-dynamo-kv-store/contracts/telemetry.md).
Alert rules and their tests are in `ops/prometheus/alerts.yml` and `ops/prometheus/alerts_test.yml`.

## Service SLOs (what clients experience)

| SLI | Good event | SLO | Metric | Alert | Status |
|-----|-----------|-----|--------|-------|--------|
| Write availability | A `put` is acknowledged by W nodes within 500 ms | 99.99% | `dynamo.request.duration{operation="put"}` | `RequestSuccessLow` | Built |
| Read availability | A `get` returns a value, several versions, or "not found" within 500 ms | 99.99% | `dynamo.request.duration{operation="get"}` | `RequestSuccessLow` | Built |
| Write latency | A successful `put` finishes within 300 ms | 99.9% | `dynamo.request.duration`, bucket `le="0.3"` | `RequestLatencyHigh` | Built |
| Read latency | A successful `get` finishes within 300 ms | 99.9% | `dynamo.request.duration`, bucket `le="0.3"` | `RequestLatencyHigh` | Built |
| Freshness | A `get` 1 s after an acknowledged `put` returns it or a newer version | 99.9% | Load test report | None (test runs only) | Load tests not built yet |
| Replica convergence | An acknowledged write reaches all N nodes within 5 minutes | 99.9% | Load test report | None (test runs only) | Load tests not built yet |
| Durability | An acknowledged write is still readable at the end of a run | 100%, apart from §12 | Load test report | None (test runs only) | Load tests not built yet |

- **Failures** are `read_failed`, `unavailable`, and `write_outcome_unknown`. `not_found` is a correct answer.
  `invalid_request` and `too_large` are the client's mistake and are left out.
- **Latency** counts only successful requests with values up to 100 KB (`size="small"`).
- **Why 99.99% and not the paper's 99.9995%:** a one-hour test at 500 requests per second would allow only 9 failures,
  too few to tell a real problem from chance. 99.99% allows 180 (design §8.1).

### How the service SLO alerts work

An alert fires when failures use up the **error budget** (0.01% for availability, 0.1% for latency) too fast, and only
while both of its windows are over the limit (design §8.3):

| Speed | Failure rate compared with the budget | Windows | Meaning |
|-------|---------------------------------------|---------|---------|
| `fast` | 14.4 times | 1 hour and 5 minutes | A month's budget would be gone in about 2 days |
| `slow` | 6 times | 6 hours and 30 minutes | A month's budget would be gone in about 5 days |

The long window stops one bad minute from paging anyone. The short window lets the alert stop soon after the problem is
fixed. Prometheus keeps the error ratios as recording rules named `dynamo:request_errors:ratio_rate<window>` and
`dynamo:request_slow:ratio_rate<window>`, which the Cluster dashboard also uses for its "error budget left" panel.

## Component targets (why a service SLO is at risk)

These alert after being missed for 5 minutes.

| Component | SLI | Target | Alert | Status |
|-----------|-----|--------|-------|--------|
| Coordinator | Share of requests finished within 200 ms at the coordinator | 99.9% | `CoordinatorLatencyHigh` | Built |
| Storage engine | Share of local reads finished within 50 ms, over 1 minute, per node | 99% | `StorageReadSlow` | Built |
| Versioning | Share of writes whose clock has at most 10 entries | 99.9% | `VectorClocksLarge` | Built |
| Partitioning | Share of nodes whose load is more than 15% from the average | At most 20% | `LoadUnbalanced` | Metric built, alert in Story 6 |
| Versioning | Share of reads that return exactly one version | 99.94% | `VersionConflictsHigh` | Story 3 |
| Gateway | Time for a new ring map to reach every healthy node | 10 s | `RingPublishSlow` | Story 4 |
| Replication | Time tokens spend with fewer than N copies after a removal | 10 minutes | `ReplicationDegraded` | Story 4 |
| Hinted handoff | Hints delivered within 60 s of a node's recovery | 99% | `HintDeliverySlow` | Story 2 |
| Anti-entropy | Time since each token was last compared | 10 minutes | `RepairOverdue` | Story 2 |
| Failure detection | Time to mark a crashed peer as down | 1 s | `FailureDetectionSlow` | Story 2 |
| Client library | "Merge and save" calls that succeed | 99.99% | `MergeFailuresHigh` | Story 3 |
| Console | Age of the data shown | 30 s | `ConsoleDataOld` | Story 6 |
| Gateway, storage | Gateway unreachable, failed checksum | Alert at once | `GatewayUnreachable`, `StorageCorruption` | Story 2 |

## Where to see them

- **Grafana** (`localhost:3000`, after `docker compose -f ops/docker-compose.yml up -d`): the Cluster dashboard shows
  success rate, p99.9 latency against the 300 ms line, load per node, coordinator latency, and the error budget left. The
  Node dashboard shows storage latency against the 50 ms line, memtable size, background work, and clock size.
- **Prometheus** (`localhost:9090/alerts`): every alert and whether it is firing.
- **Checking the rules:** `ops/check.sh` runs the rule tests. It needs Docker.
