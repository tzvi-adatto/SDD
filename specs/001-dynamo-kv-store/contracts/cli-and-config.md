# Contract: Commands and Configuration

Covers FR-007, FR-033, FR-036, and design §2.5 and §6. Tags such as (DU-1) refer to approved
[design updates](../research.md#design-updates).

## Commands

`bin/dynamo <command> [--config file] [options]`

The sample client is a separate program, `bin/dynamo-cart`. See [sample-client.md](./sample-client.md).

| Command | What it does | Options |
|---------|--------------|---------|
| `cluster` | Runs a gateway, load balancer, console, and nodes in one process | `--nodes 3`, `--data-dir ./data` |
| `gateway` | Runs the gateway | `--data-dir`, `--recover` (DU-9) |
| `lb` | Runs a load balancer | `--gateway host:port`, `--data-dir` |
| `node` | Runs one storage node | `--gateway host:port`, `--data-dir`, `--failure-domain name` |
| `console` | Runs the console | `--gateway host:port` |

- A command prints its addresses once it is ready. It stops cleanly on Ctrl-C, and nodes write their memtables
  to disk first.
- Exit codes: 0 for a normal stop, 1 for a startup failure, and 2 for bad options or settings.
- `cluster` restarts existing nodes when it finds their data. `--nodes` then starts only the missing ones.
- Until the console is built (Story 6), `cluster` starts no console.
- `cluster` keeps its data in `gateway/`, `lb/`, and `node-1/`, `node-2/`, and so on, inside `--data-dir`.

## Settings

A Java properties file. A command option overrides the file. Unknown names and invalid values stop startup with
a clear message.

| Name | Default | Meaning and tradeoff |
|------|---------|----------------------|
| `cluster.n` | 3 | Copies of each token. More copies survive more failures but use more space |
| `cluster.w` | 1 | Acknowledgements needed for a write. 1 keeps writes available but can lose a write in a crash |
| `cluster.r` | 2 | Default answers needed for a read. Higher is fresher but slower |
| `request.timeout.ms` | 500 | Limit for a whole read or write |
| `peer.reply.timeout.ms` | 100 | Limit for a peer's first reply. Lower reacts faster but risks false alarms |
| `peer.down.after.misses` | 3 | Missed replies before a peer is marked down |
| `peer.ping.interval.ms` | 1000 | How often a down peer is checked |
| `ring.tokens.min.per.node` | 16 | Q doubles when the average would fall below this |
| `transfer.retry.interval.ms` | 60000 | How often a postponed token transfer is tried again |
| `value.max.bytes` | 1048576 | Largest value |
| `key.max.bytes` | 1024 | Largest key |
| `storage.memtable.bytes` | 67108864 | Memtable size that triggers a flush. Larger means fewer files but more data lost in a crash |
| `storage.compaction.files` | 4 | Similar-size files that trigger a merge |
| `handoff.check.interval.ms` | 10000 | How often substitutes try to return data |
| `repair.interval.ms` | 600000 | Longest time between comparisons of a token |
| `background.read.p99.limit.ms` | 50 | Background work slows as storage reads approach this |
| `lb.http.address` | 127.0.0.1:8080 | Client API |
| `console.http.address` | 127.0.0.1:8081 | Console. There is no login, so keep it local |
| `gateway.address` | 127.0.0.1:7000 | Gateway TCP address |
| `telemetry.endpoint` | http://localhost:4317 | OpenTelemetry Collector. Empty turns export off |
| `telemetry.trace.sample.ratio` | 1.0 | Share of requests traced. Lower it for load tests |

N, W, and R are fixed when the gateway first creates the ring map. Starting with different values later stops
startup with an error.
