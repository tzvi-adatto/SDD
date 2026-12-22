# Gateway and token planner

**What it does.** Decides which node holds which token and tells every node and load balancer. It is not on the path of
reads and writes.

**How it is used.** `Gateway.start(settings, dataDir)` in `dynamo.gateway`, or `bin/dynamo gateway --data-dir <folder>`.
Nodes send `REGISTER`. A new node gets tokens from `JoinPlanner.join(...)`, a known node ID keeps its tokens, and a
changed address publishes a new version. Every map is checked with `RingMap.checkPublishable`, saved by `RingStore`
together with the membership history, and only then pushed to every node (repeated each second until it arrives).
Load balancers send `REGISTER_LB` and get the node list.

`JoinPlanner` is a pure function: the same map, node, and seed give the same plan. It doubles Q while nodes would have
fewer than 16 tokens each, lets the new node steal about Q ÷ nodes primaries at random, keeps the donor as a replica while
there are fewer than N nodes (DU-15), and then moves replicas from the busiest nodes to the new node only. No token gets
more than one new holder (DU-2), and failure domains are spread first.

**Design.** §2.3, §2.5, DU-2, DU-4, DU-15, DU-18.

**Settings.** `gateway.address`, `ring.tokens.min.per.node`, `cluster.n`, `cluster.w`, `cluster.r`.

**Known limits.** Joins do not copy data yet (Story 4), so nodes must join before data is stored. Removing nodes, the
console, `--recover`, and pinging nodes for the console are later stories.
