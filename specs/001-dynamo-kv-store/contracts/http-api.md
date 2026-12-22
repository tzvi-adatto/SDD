# Contract: HTTP APIs

Covers FR-001 to FR-005, FR-016, and FR-034 to FR-036. Tags such as (DU-1) refer to approved
[design updates](../research.md#design-updates).

## Client API (load balancer, default port 8080)

The key is the single path segment after `/kv/`, percent-encoded as bytes. It is 1 to 1,024 bytes long after
decoding.

### GET /kv/{key}

| Input | Where | Rule |
|-------|-------|------|
| `r` | Query, optional | Integer from 1 to N. Above the cluster default, the read is a critical read |

**200**: one or more versions

```json
{
  "versions": [{ "value": "YXBwbGU=" }, { "value": "cGVhcg==" }],
  "context": "AQIDBA"
}
```

Values are base64. More than one version means they are concurrent. `context` covers all of them and must be
passed back unchanged.

### PUT /kv/{key}

| Input | Where | Rule |
|-------|-------|------|
| Value | Request body, raw bytes | 0 to 1,048,576 bytes |
| `X-Dynamo-Context` | Header, optional | Context from a `get` or `put`. Leave it out only for a new key. If it is missing or out of date and the key exists, the value is kept as a concurrent version |

**200**: `{ "context": "AQIDBQ" }`, the context of the new version.

A put replaces every version its context covers. A client that received several versions and has not merged
them will discard the others by writing.

### Tracing

Both operations accept the optional standard `traceparent` header. See [telemetry.md](./telemetry.md#traces).

### Errors

Body: `{ "error": "CODE", "message": "explanation", "traceId": "..." }`

| Status | Code | Meaning | What the client can do |
|--------|------|---------|------------------------|
| 400 | `INVALID_REQUEST` | Bad key, context, or R | Fix the request |
| 404 | `NOT_FOUND` | The nodes that answered have no value. During a partition, others may (design §7) | Treat as missing |
| 413 | `TOO_LARGE` | Key or value is over its limit; nothing was stored | Send less data |
| 503 | `READ_FAILED` | Fewer than R nodes answered in time | Retry |
| 503 | `UNAVAILABLE` | No node could be reached; a write was not stored (DU-10) | Retry |
| 504 | `WRITE_OUTCOME_UNKNOWN` | The write may or may not be stored | Get the key, then decide whether to retry |

Every request ends within 500 ms plus network time to the client.

## Console API (default port 8081, local connections only)

| Request | Result |
|---------|--------|
| `GET /` | The console page |
| `GET /api/status` | Node health, load, latency, success rate, hints, repairs, transfers, alerts, N/R/W, and the age of the data |
| `GET /api/ring` | Ring version, and each token's primary and replicas |
| `POST /api/nodes` | Starts a node on this machine. Optional body: `{ "failureDomain": "rack-1" }`. Uses a new data folder `node-<number>` next to the gateway's. Returns 202 and the node ID once the node has registered |
| `DELETE /api/nodes/{nodeId}` | Starts the removal of a running node. Returns 202 |
| `DELETE /api/nodes/{nodeId}?lost=true` | Starts the removal of a permanently lost node. Returns 202, or 409 if the node still answers (DU-16) |
| `POST /api/tokens/{token}/repair` | Starts anti-entropy for one token. Returns 202 |
| `GET /api/changes` | Membership history, including repairs, newest first |

- Requests that change something must carry the header `X-Dynamo-Confirm: yes`. The page sends it after the
  administrator confirms. It also stops other websites from triggering actions through the browser.
- If the gateway is down, changes return 503 and reads return the last known data with its age.
