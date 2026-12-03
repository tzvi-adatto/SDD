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
| `docs/` | Reference material, including the Dynamo paper |

## References

- DeCandia et al., *Dynamo: Amazon's Highly Available Key-value Store*, SOSP 2007 ([PDF](https://cdn.amazon.science/ac/1d/eb50c4064c538c8ac440ce6a1d91/dynamo-amazons-highly-available-key-value-store.pdf))
- [GitHub Spec Kit](https://github.github.com/spec-kit/) and its [quickstart](https://github.github.com/spec-kit/quickstart.html)
