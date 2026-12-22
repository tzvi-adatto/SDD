# Client library

**What it does.** Lets a Java application read and write keys through the load balancer (contracts/client-library.md).

**How it is used.** In the `client` module, package `dynamo.client`:

```java
try (DynamoClient client = DynamoClient.connect(URI.create("http://localhost:8080"))) {
    Context context = client.put(key, Context.empty(), value);   // a new key
    Optional<GetResult> found = client.get(key);                  // empty means not found
    client.put(key, found.orElseThrow().context(), newValue);     // an update
}
```

**What to do after each result.**

| Result | Next step |
|--------|-----------|
| Success | Keep the returned context for the next update |
| Not found | Treat the key as missing and write it with `Context.empty()` |
| Several values | Show any of them, and merge before the next update |
| `InvalidRequestException` | Fix the request. Nothing was stored |
| `ReadFailedException` | Try again. Nothing was changed |
| `UnavailableException` | Try again later with the same context. Nothing was stored |
| `WriteOutcomeUnknownException` | Get the key. If the new value is there, it was stored. If not, it may still appear |

**Design.** §3, §4, §8.

**Settings.** None. A call waits at most 2 seconds.

**Known limits.** The library never sends a write twice. Java's HTTP client may repeat a `get` if the connection closes
before any answer. `mergeAndSave`, `get(key, r)`, and telemetry in the client come in Stories 3, 5, and 6.
