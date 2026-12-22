# Coordinators

**What it does.** Runs quorum reads and writes.

**How it is used.** `dynamo.node.coordinator`:

- `RequestRouter` handles requests from the load balancer. It coordinates reads itself and passes writes to the token's
  primary, because one coordinator per key creates fewer conflicts.
- `PutCoordinator` handles one write per key at a time: it reads the stored versions, picks the new clock, stores the
  version, and sends it to the whole preference list. It answers after W acknowledgements, and the rest follow.
- `GetCoordinator` asks all N nodes, waits for R answers, and returns every version that no other replaces.
- `Quorum` waits for enough answers, or stops early when too few can still arrive.

**Design.** §2.4, §3, §4.

**Settings.** `cluster.w`, `cluster.r`, `request.timeout.ms`.

**Known limits.** If the primary does not answer, the write fails with "outcome unknown" instead of moving to a replica.
Substitutes, hinted writes, read repair, and R per request come in Stories 2, 3, and 5.
