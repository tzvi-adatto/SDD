# Implementation Plan: Dynamo-Style Distributed Key-Value Store

**Branch**: `001-dynamo-kv-store` | **Date**: 2026-12-15 | **Spec**: [spec.md](./spec.md)

## Summary

Build the key-value store described in `design_spec.md` in Java. Clients use `get` and `put` over HTTP
through a load balancer. Storage nodes talk to each other over TCP, keep N copies of each token, track
versions with vector clocks, and repair themselves after failures. A gateway manages membership and stays
off the read and write path.

Each node stores data in its own memtable and sorted-file engine, because design §2.4 specifies that engine
in detail. [research.md](./research.md) explains this and the other technical choices.

## Technical Context

**Language/Version**: Java 25 (long-term support release), using virtual threads

**Primary Dependencies**: JDK HTTP server, HTTP client, and sockets; Jackson (JSON); OpenTelemetry Java SDK.
Versions are pinned in the parent `pom.xml`.

**Monitoring**: OpenTelemetry Collector, Prometheus, and Grafana, plus Jaeger to store traces, run with Docker
Compose. See [telemetry.md](./contracts/telemetry.md).

**Storage**: Custom engine from design §2.4: in-memory sorted map, immutable sorted files with a checksum per
block, size-tiered compaction, and no write-ahead log. No external database.

**Testing**: JUnit for unit, integration, and fault tests; a load generator using HdrHistogram for the SLO
runs

**Target Platform**: macOS or Linux with JDK 25. Docker is needed only for the monitoring tools.

**Project Type**: Distributed service plus a client library and a web console

**Performance Goals**: 99.9% of requests within 300 ms end to end and 200 ms at the coordinator, at 500
requests per second (design §8)

**Constraints**: 500 ms request timeout; 100 ms reply limit between peers; values up to 1 MB; keys up to 1 KB;
reads and writes work without the gateway

**Scale/Scope**: 30 nodes, N = 3, and 1 million keys on one machine for testing; designed for hundreds of
nodes

## Constitution Check

*GATE: Must pass before Phase 0 research. Re-check after Phase 1 design.*

| Rule | Before research | After design |
|------|-----------------|--------------|
| Plan cites the relevant design sections (Workflow) | Pass | Pass: see the component table below |
| No dependency on an unresolved **To fill** item (II) | Pass: none remain | Pass |
| Plan agrees with `design_spec.md` (II) | Pass | Pass: planning found eleven details the design did not cover. They were approved on 2026-12-15 and added to `design_spec.md` (DU-1 to DU-11 in [research.md](./research.md#design-updates)). DU-12 to DU-19 were added the same way on 2026-12-17 |
| Documentation work is included (I, Workflow) | Pass | Pass: see "Documentation" below |
| Departures from the paper are labeled (I) | Pass | Pass: the plan adds no unlabeled departure; DU-12 and DU-14 are labeled in design §3 and §4 |

No violations need justification, so Complexity Tracking is omitted.

## Components

All packages are under `dynamo`.

| Component | Package | Design | Requirements |
|-----------|---------|--------|--------------|
| Client library | `client` | §4, §8 | FR-001, FR-015, FR-015a |
| Sample client | `sample` | §8 | FR-015b |
| Load balancer | `lb` | §2.4, §7 | FR-002 to FR-005, FR-017 |
| Coordinator | `node.coordinator` | §2.4, §3–5 | FR-005, FR-008, FR-009, FR-013, FR-016, FR-018 |
| Ring map and substitute walk | `ring` | §2.2, §2.3 | FR-006, FR-018 |
| Token and replica planner | `gateway.planner` | §2.3, §2.5, §7 | FR-026 to FR-030, FR-033 |
| Gateway | `gateway` | §2.5 | FR-026 to FR-032 |
| Vector clocks and version sets | `versioning` | §3, §4 | FR-010 to FR-012, FR-014 |
| Storage engine | `storage` | §2.4, §7 | FR-021, FR-024 |
| Hinted handoff | `node.handoff` | §7 | FR-019 |
| Anti-entropy | `node.repair` | §7 | FR-020, FR-021, FR-025 |
| Token transfer | `node.transfer` | §2.5 | FR-028, FR-029 |
| Failure detection | `net.health` | §7 | FR-017, FR-022 |
| TCP transport | `net` | §2.4 | FR-017, FR-032 |
| Background work limit | `node.throttle` | §7 | FR-023 |
| Console | `console` | §9 | FR-034 to FR-036 |
| Telemetry | `obs` | §10 | FR-037, FR-038 |
| Commands and settings | `cli`, `config` | §2.5, §6 | FR-007 |

The planner, ring map, vector clocks, and storage engine have no network code, so they can be unit tested
alone. The planner is a pure function: the same map, request, and random seed always give the same result.

## Project Structure

### Documentation (this feature)

```text
specs/001-dynamo-kv-store/
├── plan.md
├── research.md
├── data-model.md
├── quickstart.md
├── contracts/
│   ├── http-api.md          # Client API and console API
│   ├── client-library.md    # Java client
│   ├── sample-client.md     # Command-line shopping cart
│   ├── node-protocol.md     # TCP messages
│   ├── telemetry.md         # Metrics, traces, logs, dashboards, alerts
│   └── cli-and-config.md    # Commands and settings
└── tasks.md                 # Created later by /speckit-tasks
```

### Source Code (repository root)

```text
pom.xml                      # Parent build, pinned versions
bin/                         # Launchers: dynamo and dynamo-cart
client/                      # Client library; does not depend on server code
├── src/main/java/dynamo/client/
└── src/test/java/
sample-client/               # Command-line shopping cart; depends only on client/
├── src/main/java/dynamo/sample/
└── src/test/java/
server/                      # Load balancer, gateway, storage node, console
├── src/main/java/dynamo/
│   ├── cli/  config/  console/  gateway/  lb/  net/
│   ├── node/  obs/  ring/  storage/  versioning/
├── src/main/resources/console/   # Static page for the console
└── src/test/java/           # Unit tests
system-tests/                # Starts real clusters through public interfaces
└── src/test/java/dynamo/
    ├── integration/  faults/  load/
ops/                         # Monitoring tools
├── docker-compose.yml
├── otel-collector/          # Receives telemetry, passes it on
├── prometheus/              # Scrape settings, alert rules, alert rule tests
└── grafana/                 # Data sources and dashboards
docs/components/             # One page per component
```

**Structure Decision**: One Maven build with four modules. The client is separate so that applications do
not pull in the server. The sample client is separate to prove that an application needs only the library. All server roles share one module and one program because they share the transport,
ring map, and telemetry code. System tests are separate because they use all three other modules.

## Build Order

Each step ends with a working demonstration of its user story.

1. **Foundation**: build files, configuration, transport, vector clocks, ring map, OpenTelemetry
   setup, and the monitoring tools in `ops/` with an empty Cluster dashboard.
2. **Story 1, store and retrieve**: storage engine, coordinator, load balancer, client, and a gateway that
   registers nodes and assigns tokens while the cluster is empty.
3. **Story 2, failures**: failure detection, substitutes, hinted handoff, anti-entropy, corruption recovery,
   node restart, and gateway restart.
4. **Story 3, conflicts**: read repair, "merge and save", the set example, and the sample client.
5. **Story 4, grow and shrink**: token transfer, replica evening, donor failure, and removal.
6. **Story 5, stricter reads**: per-request R.
7. **Story 6, monitoring**: the console, the remaining dashboard panels, and a check that every SLO has a
   working metric and alert.
8. **Load and latency runs** against the success criteria.

Steps 2 to 6 each add the metrics, spans, log events, dashboard panels, and alerts for what they build, so each
story can be watched in Grafana as soon as it works.

Step 2 must handle data safely, but joins to a cluster that already holds data are not supported until
step 5. Vector clocks and returning several versions are part of step 2, because every stored value needs
them.

## Documentation

This section covers FR-039.

- Each component gets a page in `docs/components/` covering what it does, how it is used, its design section,
  its settings, and its known limits. The page is written in the same task as the component.
- Every public Java class and method has Javadoc stating inputs, outputs, and errors.
- The files in `contracts/` are updated in the same change as the interface they describe.
- The README gets a short "run a cluster" section, checked by someone new to the project (SC-012).

## Main Risks

| Risk | Response |
|------|----------|
| One laptop runs all 30 nodes, so they compete for processor and disk time | Low-pause garbage collector, background work limit, and a report of machine load with every result |
| 99.99% success allows only 180 failures in 1.8 million requests | Measure it in the baseline run only (SC-002), and report every failure with its trace |
| Each write reads the key's stored versions first (DU-12), and clocks have no size limit (DU-14) | Track coordinator latency and clock size in every load run |
| Sending all writes to the primary may miss the latency target with popular keys (design §12) | Measure in the popular-keys run; changing it needs a design change first |
| Recording every trace at full load would overload Jaeger and slow the cluster | Lower the sampling rate in load runs; metrics still count every request |
| The storage engine is the largest piece of custom code | Build it first in Story 1 and test it against a simple in-memory model with random operations |
