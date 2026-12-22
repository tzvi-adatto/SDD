# Load balancer

**What it does.** The HTTP entrance for clients (contracts/http-api.md). It checks each request and passes it to a random
node.

**How it is used.** `bin/dynamo lb --data-dir <folder> [--gateway host:port]`, or `LoadBalancer.start(...)` in `dynamo.lb`.
It decodes the percent-encoded key, enforces the key and value limits before anything is stored, and turns node errors
into HTTP status codes. If a node certainly did not get a request, the next node is tried. A read is also tried on another
node if one does not answer, but a write is not, because it may have been stored. It gets the node list from the gateway
and asks again every 5 seconds. It measures the service SLIs (`dynamo.request.duration`) and starts each trace.

**Design.** §1, §2.4, §8.4, DU-4, DU-10.

**Settings.** `lb.http.address`, `gateway.address`, `key.max.bytes`, `value.max.bytes`, `request.timeout.ms`.

**Known limits.** `?r=` is refused until Story 5. It does not save the node list or track peer health yet (Story 2).
