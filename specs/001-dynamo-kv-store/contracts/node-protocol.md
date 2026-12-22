# Contract: TCP Protocol Between Components

Covers design §2.4, §2.5, and §7. Used by the load balancer, nodes, gateway, and console. Clients never use it.
Tags such as (DU-1) refer to approved
[design updates](../research.md#design-updates).

## Frame

All numbers are big-endian.

| Field | Size | Notes |
|-------|------|-------|
| Length | 4 bytes | Bytes after this field; at most 8 MB |
| Protocol version | 1 byte | 1. Other versions close the connection |
| Type | 1 byte | See below |
| More | 1 byte | 1 if another frame continues this body, otherwise 0 |
| Request ID | 8 bytes | Chosen by the sender; replies repeat it |
| Ring version | 8 bytes | The sender's; 0 if it has no ring map |
| Time left | 4 bytes | Milliseconds until the request expires; 0 means no limit |
| Trace context | 25 bytes | Trace ID, span ID, and flags; all zeros if there is no trace |
| Body | Variable | Byte arrays and text have a 4-byte length first |

- Type codes: requests are 1 to 21 in the order of the table below. Replies are `ACCEPTED` (64), `OK` (65), `PONG` (66),
  `FOUND` (67, versions), `STORED` (68, new context), `DIGESTS` (69), `POSITIONS` (70), `BATCH` (71, keys and versions),
  `RING` (72), `NODES` (73), `TEXT` (74, JSON for the console), and `FAILURE` (75, an error code and a message).
- A ring map is sent as JSON text, the same form the gateway and nodes save to disk.
- A component uses one connection for the requests it sends to another, so a pair of components has one connection in
  each direction.

Replies may arrive in any order. A body over the limit is sent in several frames with the same request ID, and `More` is
0 only in the last one (DU-17).

## Messages

| Message | From → to | Body | Reply |
|---------|-----------|------|-------|
| `CLIENT_GET` | Load balancer → node | key, R or none | `ACCEPTED`, then the versions; the context is the clock that covers them |
| `CLIENT_PUT` | Load balancer → node | key, context, value | `ACCEPTED`, then new context |
| `COORDINATE_PUT` | Node → coordinator | key, context, value | `ACCEPTED`, then new context |
| `REPLICA_GET` | Coordinator → node | key | Versions, including any held as hints |
| `REPLICA_PUT` | Coordinator → node | key, versions, intended node if this is a hint | `OK` |
| `PING` | Any → any | none | `OK` with node ID and ring version |
| `HINT_OFFER` | Substitute → node | keys and version digests (DU-7) | The digests it lacks |
| `TREE_COMPARE` | Node → node | token, tree level, hashes | Positions that differ |
| `RANGE_DIGESTS` | Node → node | token, leaf numbers | Keys and version digests |
| `FETCH_VERSIONS` | Node → node | keys and digests | Versions |
| `REGISTER` | Node → gateway | node ID, address, failure domain | Ring map |
| `REGISTER_LB` | Load balancer → gateway | address | Node list (DU-4) |
| `GET_RING` | Any → gateway or node | none | Ring map |
| `PUSH_RING` | Gateway → node | ring map | `OK` |
| `PUSH_NODES` | Gateway → load balancer | node list (DU-4) | `OK` |
| `START_TRANSFER` | Gateway → source node | token, target | `ACCEPTED`, then `OK` when the copy is complete |
| `TRANSFER_CHUNK` | Source → target | token, keys and versions | `OK` |
| `ADD_NODE`, `REMOVE_NODE`, `REPAIR_TOKEN`, `GET_STATUS` | Console → gateway | As in the console API. `REMOVE_NODE` carries the node ID and whether the node is lost (DU-16) | Result |

## Error replies

| Code | Meaning | What the sender does |
|------|---------|----------------------|
| `STALE_RING` | The sender's ring version is older | Gets the newer map from the gateway, or from this node if the gateway is down, then retries |
| `NOT_RESPONSIBLE` | The receiver is not in the preference list and is not being used as a substitute | Refreshes the map and retries |
| `QUORUM_FAILED` | Too few nodes answered | Returns the matching client error |
| `INVALID` | Malformed request | Does not retry |
| `INTERNAL` | Unexpected failure | Uses another node for this request |

`STALE_RING` applies to `COORDINATE_PUT`, `REPLICA_GET`, and `REPLICA_PUT`. Ring, ping, registration, and load
balancer messages skip the check.

## Timing

- A reply of any kind, including `ACCEPTED`, must arrive within 100 ms, or it counts as missed (DU-1).
- After `ACCEPTED`, the sender waits for the time left on the request.
- The load balancer starts each request with 500 ms. Each step passes on what remains.
- Background messages have no request timeout but stop if the peer is marked down.
