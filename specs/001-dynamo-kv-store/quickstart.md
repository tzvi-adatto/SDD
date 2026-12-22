# Quickstart: Run and Check a Cluster

These steps show that the finished system works. They will not run until the code exists. Interfaces are
defined in [contracts/](./contracts/).

## Prerequisites

- JDK 25 and Maven 3.9
- Docker, only for step 7
- `curl`

## 1. Build and start

```sh
mvn package
bin/dynamo cluster --nodes 3
```

**Expected**: the load balancer, console, gateway, and node addresses are printed, followed by "ready".

## 2. Store, read, and update (Story 1)

```sh
curl -X PUT --data-binary 'apple' localhost:8080/kv/cart-1
curl localhost:8080/kv/cart-1
curl -X PUT -H 'X-Dynamo-Context: <context from the get>' --data-binary 'pear' localhost:8080/kv/cart-1
curl -i localhost:8080/kv/no-such-key
```

**Expected**: each put returns a context. The first get returns `YXBwbGU=`, which is "apple" in base64. The last
get returns 404 `NOT_FOUND`. A new get of `cart-1` returns only "pear".

## 3. Create and merge a conflict (Story 3)

```sh
curl -X PUT -H 'X-Dynamo-Context: <same context>' --data-binary 'kiwi' localhost:8080/kv/cart-1
curl -X PUT -H 'X-Dynamo-Context: <same context>' --data-binary 'plum' localhost:8080/kv/cart-1
curl localhost:8080/kv/cart-1
```

Use the same context, from one new get, in both puts.

**Expected**: the get returns two versions and one context. Putting a merged value with that context leaves one
version. The client library does this with `mergeAndSave`.

Now do the same with the sample client. Run `bin/dynamo-cart groceries` in two terminals, A and B:

| Step | Terminal | Type | Expected |
|------|----------|------|----------|
| 1 | A | `add milk` | Saved |
| 2 | B | `show` | milk |
| 3 | A | `add eggs`, then `add tea` | Saved twice |
| 4 | B | `add bread`, without `show` first | Saved, using B's old context |
| 5 | A | `show` | Two versions: "eggs, milk, tea" and "bread, milk" |
| 6 | A | `merge` | bread, eggs, milk, tea |
| 7 | B | `show` | bread, eggs, milk, tea |

If a `show` does not include the latest change yet, wait a moment and repeat it.

## 4. Stricter read (Story 5)

```sh
curl 'localhost:8080/kv/cart-1?r=3'
curl -i 'localhost:8080/kv/cart-1?r=4'
```

**Expected**: the first succeeds while all three nodes are up. The second returns 400.

## 5. Failure and recovery (Story 2)

Run the parts as separate processes so that one can be killed. In separate terminals:

```sh
bin/dynamo gateway --data-dir data/gw
bin/dynamo lb      --data-dir data/lb
bin/dynamo node    --data-dir data/n1     # repeat for n2, n3, and n4
```

1. Put some keys. Kill one node with `kill -9`, then put and get more keys. **Expected**: requests succeed.
2. Get a key with `?r=3`. **Expected**: 503 if the killed node is in its preference list.
3. Start the node again with the same data directory. **Expected**: it keeps its tokens and receives missed
   writes within 60 seconds.
4. Stop the gateway, then put and get. **Expected**: requests succeed.

## 6. Grow and shrink (Story 4)

With the gateway running again, start a fifth node while repeating gets in a loop, then remove it from the
console.

**Expected**: no get fails, the ring version goes up, and every token still has three holders.

## 7. Monitoring (Story 6)

```sh
docker compose -f ops/docker-compose.yml up -d
```

Start Docker first. The tools can be started before or after the cluster. Then send some requests.

| Open | Expected |
|------|----------|
| Prometheus, `localhost:9090/targets` | The Collector target is up |
| Grafana, `localhost:3000` | The Cluster dashboard shows request rate, latency, and success rate within 30 seconds |
| Grafana, Explore, Jaeger | A request's trace shows the load balancer, coordinator, replicas, and storage steps |
| Console, `localhost:8081` | All nodes are up |

Then check failures:

1. Kill a node. **Expected**: the console shows it as down within 30 seconds.
2. Stop the gateway. **Expected**: `GatewayUnreachable` appears in the console and Grafana within about 30 seconds,
   and requests still succeed.
3. Stop the monitoring tools with `docker compose -f ops/docker-compose.yml stop`. **Expected**: puts and gets still
   succeed, and the console marks its data as out of date.

Metrics, dashboards, and alerts are defined in [telemetry.md](./contracts/telemetry.md).

## 8. Automated checks

| Command | Covers |
|---------|--------|
| `mvn test` | Unit tests |
| `mvn verify` | Unit, integration, and fault tests |
| `ops/check.sh` | Collector and Prometheus settings, and alert rule tests (needs Docker) |
| `mvn verify -Pload` | One-hour load runs against SC-001 to SC-003, SC-009, SC-014, and SC-015, plus the failure and membership runs |

The load run needs about 20 GB of free disk space and an otherwise idle machine. Its report is written to
`system-tests/target/load-report/`.
