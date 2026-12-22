# Storage node

**What it does.** Runs one node: it stores its tokens, answers other nodes, and coordinates client requests.

**How it is used.** `StorageNode.start(settings, dataDir, failureDomain)` in `dynamo.node`, or
`bin/dynamo node --data-dir <folder> [--gateway host:port] [--failure-domain name]`. On startup it locks its folder, loads
its identity and raises its run number (`NodeIdentity`), opens its storage, loads its saved ring map, and registers with
the gateway. It saves every newer map to disk before using it. `TokenTenure` remembers since when the node has held each
token, which decides whether a clock entry may be continued (DU-12).

Its data folder holds `node.json` (ID and run number), `ring.json`, `store/` (sorted files and `files.json`), and `lock`.

**Design.** §2, §2.5 "If a node restarts after an outage", §3.

**Settings.** `gateway.address`, the storage settings, `peer.reply.timeout.ms`.

**Known limits.** A node needs the gateway to start. Starting from a saved map while the gateway is down, stale-map
handling, hints, and anti-entropy are Story 2.
