# Telemetry

**What it does.** Sends each component's metrics, traces, and logs to the OpenTelemetry Collector without ever delaying a
request.

**How it is used.** `Telemetry.start(settings, service, instanceId)` in `dynamo.obs` gives each component its own
OpenTelemetry instance, also in `cluster` mode. Metrics are exported every 5 seconds. Spans and logs are batched and
dropped if the queue is full. `RequestMetrics` creates the Story 1 metrics. `Tracing` carries the trace context in the HTTP
`traceparent` header and in each TCP frame. `EventLog` writes one JSON record per event and prints warnings to the
terminal. If the Collector cannot be reached, one warning is printed and the data is dropped.

**Design.** §10, DU-8, DU-11. SLOs and alerts: [../slos.md](../slos.md).

**Settings.** `telemetry.endpoint` (empty turns export off), `telemetry.trace.sample.ratio`.

**Known limits.** Keys and values are never recorded. Metrics for Stories 2 to 6 are not built yet.
