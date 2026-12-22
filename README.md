# SDD Implementation of Amazon Dynamo

Ari Zelefsky & Tzvi Adatto · COM 3800 Intro to Distributed Systems, Fall 2026

## About

This project is our implementation of [Dynamo](https://cdn.amazon.science/ac/1d/eb50c4064c538c8ac440ce6a1d91/dynamo-amazons-highly-available-key-value-store.pdf), Amazon's highly available, eventually consistent key-value store. We build it with **Spec Driven Development (SDD)**: we design the system first, write it up as a spec, and then use [GitHub Spec Kit](https://github.github.com/spec-kit/) with a command-line LLM agent to implement it from that spec.

The work has two parts:

1. **Design.** Lay out the system's components: partitioning, replication, versioning and reconciliation, fault tolerance, and a monitoring and control UI. Define SLIs and SLOs for each component, add an observability layer (OpenTelemetry, Prometheus, Grafana), and review the design for weak spots.
2. **Build.** Follow the Spec Kit workflow (constitution → specify → clarify → plan → tasks → implement) to generate the implementation from the design.

## Repository layout

| Path | Contents |
| --- | --- |
| `design_spec.md` | Our design spec (draft), built from our Dynamo presentation |
| `docs/` | Reference material, including the Dynamo paper; `docs/components/` has one page per component, and `docs/slos.md` lists the SLOs |
| `specs/` | Spec Kit files: spec, plan, contracts, and tasks |
| `client/`, `server/`, `sample-client/`, `system-tests/` | The code, built with Maven |
| `ops/` | Monitoring tools: OpenTelemetry Collector, Prometheus, Grafana, Jaeger |
| `bin/` | Launchers |

## Status

User Story 1 is built: a cluster stores, returns, and updates keys through a load balancer, with three copies of each
key, vector clocks, and SLO metrics and alerts. Failures, conflicts, joins with data, stricter reads, and the console come
next. See [specs/001-dynamo-kv-store/tasks.md](specs/001-dynamo-kv-store/tasks.md) for the full task list and
[docs/slos.md](docs/slos.md) for the SLOs.

## Run a cluster

You need JDK 25 and Maven 3.9.

```sh
mvn package
bin/dynamo cluster --nodes 3
```

In another terminal:

```sh
curl -X PUT --data-binary 'apple' localhost:8080/kv/cart-1      # returns a context
curl localhost:8080/kv/cart-1                                    # "YXBwbGU=" is "apple" in base64
curl -X PUT -H 'X-Dynamo-Context: <context from the get>' --data-binary 'pear' localhost:8080/kv/cart-1
```

Press Ctrl-C to stop. Data is kept in `./data`, and the next start uses it again.

| Command | Checks |
|---------|--------|
| `mvn test` | Unit tests |
| `mvn verify` | Unit tests, plus integration tests that start real clusters |
| `ops/check.sh` | Monitoring settings and alert rule tests (needs Docker) |

For dashboards and alerts, start Docker and run `docker compose -f ops/docker-compose.yml up -d`, then open Grafana at
`localhost:3000`.

## References

- DeCandia et al., *Dynamo: Amazon's Highly Available Key-value Store*, SOSP 2007 ([PDF](https://cdn.amazon.science/ac/1d/eb50c4064c538c8ac440ce6a1d91/dynamo-amazons-highly-available-key-value-store.pdf))
- [GitHub Spec Kit](https://github.github.com/spec-kit/) and its [quickstart](https://github.github.com/spec-kit/quickstart.html)
