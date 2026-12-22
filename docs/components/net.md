# TCP transport

**What it does.** Carries every message between components (contracts/node-protocol.md).

**How it is used.** `dynamo.net`:

- `RpcServer` receives requests and answers each one on its own virtual thread. Requests that start other work
  (`CLIENT_GET`, `CLIENT_PUT`, `COORDINATE_PUT`) get `ACCEPTED` at once (DU-1).
- `RpcClient.call(...)` gives up if no reply of any kind arrives within the reply limit, so the caller can move on.
  `RpcClient.send(...)` keeps waiting until the deadline, so late replies still count.
- `RpcException.kind()` tells a request that certainly was not delivered (`NOT_SENT`) apart from one that may have been
  handled (`NO_REPLY`), and from an error reply (`REFUSED`).
- `Frame` splits bodies over 8 MB into several frames (DU-17).
- `FaultHook` lets tests delay, drop, or block messages in one process.

**Design.** §2.4 "Transport", §7 "Failure detection", DU-1, DU-17.

**Settings.** `peer.reply.timeout.ms` (first reply and connecting), `request.timeout.ms` (set by the load balancer and
passed on as time left).

**Known limits.** One connection is used per direction for each pair of components, not one per pair. Peer health
(marking a peer down after 3 misses) is Story 2.
