# Contract: Telemetry

Covers FR-037, FR-038, and design §8 and §10, using OpenTelemetry, Prometheus, and Grafana. Tags such
as (DU-8) refer to approved [design updates](../research.md#design-updates).

## Data flow

```text
load balancer, gateway, nodes, console, client library
        │  OpenTelemetry (OTLP), every 5 seconds
        ▼
OpenTelemetry Collector ──metrics──→ Prometheus (scrapes every 15 s) ──→ Grafana, console
                        ├─traces───→ Jaeger (DU-8) ───────────────────→ Grafana
                        └─logs─────→ ops/logs/dynamo.jsonl (DU-8)
```

- Telemetry never delays or fails a request. If the Collector is slow or down, data is dropped and counted,
  and the cluster keeps running.
- In `cluster` mode, each node has its own OpenTelemetry instance, so its data stays separate.
- Every item carries `service.name` (`dynamo-lb`, `dynamo-gateway`, `dynamo-node`, `dynamo-console`, or
  `dynamo-client`) and `service.instance.id` (the node ID for nodes).
- Keys and values never appear in metrics, traces, or logs. Spans use the token number instead.

## Metrics

Names are shown as OpenTelemetry defines them. Prometheus replaces dots with underscores and adds the unit and
type, so `dynamo.request.duration` becomes `dynamo_request_duration_seconds`.

Request and storage times use bucket edges at 5, 10, 25, **50**, 100, 150, **200**, 250, **300**, 400, and
**500** ms. Design §10 requires the bold ones; the others make p99.9 estimates more precise (DU-11).

| Metric | Type | Labels | From | Measures (design §8) |
|--------|------|--------|------|----------------------|
| `dynamo.request.duration` | Histogram, s | `operation`, `result`, `size` | Load balancer | End-to-end latency and success rate |
| `dynamo.coordinator.duration` | Histogram, s | `operation`, `result` | Node | Coordinator latency |
| `dynamo.node.requests` | Counter | `operation`, `role` | Node | Load balance |
| `dynamo.clock.entries` | Histogram | none | Node | Size of the clock on each write |
| `dynamo.read.versions` | Counter | `count` (`one`, `many`) | Node | Reads returning exactly one version |
| `dynamo.storage.read.duration` | Histogram, s | none | Node | Local read latency |
| `dynamo.ring.publish.duration` | Histogram, s | none | Gateway | Time for a new map to reach every healthy node |
| `dynamo.ring.version` | Gauge | none | Gateway, node | Nodes on an old map |
| `dynamo.tokens.under_replicated` | Gauge | none | Gateway | Tokens with fewer than N copies |
| `dynamo.replication.restore.duration` | Histogram, s | none | Gateway | Time to return to N copies after a removal |
| `dynamo.hints.pending` | Gauge | none | Node | Hints waiting |
| `dynamo.hints.delivery.duration` | Histogram, s | none | Node | Recovery until hints are delivered |
| `dynamo.repair.age` | Gauge, s | `token` | Primary of the token | Time since the last comparison |
| `dynamo.peer.detection.duration` | Histogram, s | none | Node, load balancer | First missed reply until marked down |
| `dynamo.peers.down` | Gauge | none | Node, load balancer | Peers considered down |
| `dynamo.gateway.reachable` | Gauge, 0 or 1 | none | Node | Gateway outage |
| `dynamo.storage.corruption` | Counter | none | Node | Failed checksums |
| `dynamo.storage.memtable.bytes` | Gauge | none | Node | Memtable size |
| `dynamo.storage.flushes`, `dynamo.storage.compactions` | Counters | none | Node | Background storage work |
| `dynamo.transfers.active` | Gauge | none | Gateway | Token transfers in progress |
| `dynamo.client.merges` | Counter | `result` | Client library | "Merge and save" success rate |
| `dynamo.console.data.age` | Gauge, s | none | Console | Age of the data shown |

`operation` is `get` or `put`. `role` is `primary` or `replica`: the node's role for the key's token. `size` is `small` for values up to 100 KB and `large` above that; latency targets use only
`small`. `dynamo.clock.entries` has bucket edges at 1, 2, 5, 10, 20, 50, and 100. `result` is `ok` or an error code from the [HTTP API](./http-api.md), in lower
case. `dynamo.client.merges` also uses `merge_failed` when the application's merge function fails. `NOT_FOUND`, `INVALID_REQUEST`, and `TOO_LARGE` are correct answers, so they count as successes.

## Traces

Trace IDs use the standard `traceparent` header over HTTP and the trace field in each
[TCP frame](./node-protocol.md#frame).

```text
client get/put            (only if the application uses OpenTelemetry)
└─ lb.request
   └─ node.route          (node G)
      └─ coordinator.get or coordinator.put
         ├─ replica.get or replica.put   (one per node asked)
         │  └─ storage.read or storage.write
         └─ ...
```

| Span attribute | Meaning |
|----------------|---------|
| `dynamo.token` | Token number |
| `dynamo.quorum.required`, `dynamo.quorum.answered` | R or W, and how many nodes answered |
| `dynamo.substitute` | True if the node stood in for another |
| `dynamo.versions.returned` | Versions in the answer |

Read repair (`repair.read`) and hint delivery (`handoff.deliver`) are separate traces linked to the request that
caused them. The load balancer decides whether to record a trace, using `telemetry.trace.sample.ratio`, unless
the client already decided.

## Logs

One JSON record per line with `time`, `level`, `service`, `nodeId`, `ringVersion`, `traceId`, `event`, and
details. Required events: `membership.changed`, `peer.down`, `peer.up`, `transfer.started`,
`transfer.finished`, `transfer.postponed`, `storage.corruption`, and `console.action`. Warnings and errors are
also printed to the terminal.

## Dashboards

Grafana loads these from `ops/grafana/` at startup, with Prometheus and Jaeger already connected.

| Dashboard | Panels |
|-----------|--------|
| Cluster | Success rate, p99.9 latency, request rate, load per node against the average, coordinator latency, error budget left |
| Node | Storage latency, memtable size, flushes, compactions, background work, clock size, ring version |
| Replication | Hints waiting, repair age, transfers, reads with several versions, clock size |
| Gateway | Ring version by node, publish time, tokens below N copies |

Latency panels mark their SLO with a line.

## Alerts

Prometheus evaluates these rules from `ops/prometheus/alerts.yml`. Grafana and the console show active alerts.
Nothing is sent by email or chat.

| Alert | Fires when | Wait |
|-------|------------|------|
| `RequestSuccessLow` | `get` or `put` failures use up the 99.99% target's error budget too fast (design §8.3) | Its windows |
| `RequestLatencyHigh` | `get` or `put` requests over 300 ms use up the 99.9% target's error budget too fast (design §8.3) | Its windows |
| `CoordinatorLatencyHigh` | Less than 99.9% finish within 200 ms | 5 min |
| `StorageReadSlow` | Less than 99% of local reads finish within 50 ms | 5 min |
| `RingPublishSlow` | A new map takes over 10 s to reach every healthy node | 5 min |
| `LoadUnbalanced` | Over 20% of nodes are more than 15% from the average load | 5 min |
| `ReplicationDegraded` | A token has had fewer than N copies for over 10 minutes after a removal | 5 min |
| `VectorClocksLarge` | Less than 99.9% of writes have a clock of 10 entries or fewer | 5 min |
| `VersionConflictsHigh` | Less than 99.94% of reads return one version | 5 min |
| `HintDeliverySlow` | Less than 99% of deliveries finish within 60 s | 5 min |
| `RepairOverdue` | A token was last compared over 10 minutes ago | 5 min |
| `FailureDetectionSlow` | Marking a peer down takes over 1 s | 5 min |
| `MergeFailuresHigh` | "Merge and save" success over 1 hour is below 99.99%, leaving out `merge_failed` | 5 min |
| `ConsoleDataOld` | Console data is over 30 s old | 5 min |
| `GatewayUnreachable` | Any node cannot reach the gateway | None |
| `StorageCorruption` | A checksum fails | None |

- `RequestSuccessLow` and `RequestLatencyHigh` each have a fast rule (14.4 times the budget over 1 hour and 5 minutes) and a
  slow rule (6 times over 6 hours and 30 minutes), told apart by a `speed` label. A rule fires while both of its windows
  are over the limit. With very few requests, a single failure can set one off.
- Prometheus keeps the error ratios of both service SLOs as recording rules, `dynamo:request_errors:ratio_rate<window>`
  and `dynamo:request_slow:ratio_rate<window>` for 5m, 30m, 1h, and 6h. [docs/slos.md](../../../docs/slos.md) lists every SLO
  with its alert.
- Freshness, convergence, and durability are measured only in test runs, so they have no alert (design §8.4).
- "None" still allows for the 5-second export and 15-second scrape.
- If Prometheus or the Collector stops, alerts stop too. The console then shows its data as out of date.

## Monitoring tools

`ops/docker-compose.yml` starts them with pinned versions. All ports accept only local connections.

| Tool | Port | Notes |
|------|------|-------|
| OpenTelemetry Collector | 4317 (input) | Prometheus scrapes it inside Docker. It forgets a stopped node's metrics after 30 s |
| Prometheus | 9090 | Keeps 7 days of data |
| Grafana | 3000 | Dashboards can be viewed without a login |
| Jaeger | 16686 | Traces are kept in memory and lost on restart |
