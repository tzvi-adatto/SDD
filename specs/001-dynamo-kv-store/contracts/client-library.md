# Contract: Java Client Library

Covers FR-001, FR-015, and FR-015a. Package `dynamo.client`.

```java
public final class DynamoClient implements AutoCloseable {
    public static DynamoClient connect(URI loadBalancer);
    public static DynamoClient connect(URI loadBalancer, OpenTelemetry telemetry);

    public Optional<GetResult> get(byte[] key);
    public Optional<GetResult> get(byte[] key, int r);

    public Context put(byte[] key, Context context, byte[] value);

    public Context mergeAndSave(byte[] key, GetResult conflict, MergeFunction merge);
}

public record GetResult(List<byte[]> values, Context context) {
    public boolean hasConflict();          // true when there is more than one value
}

@FunctionalInterface
public interface MergeFunction {
    byte[] merge(List<byte[]> values);     // called with two or more values
}

public final class Context {
    public static Context empty();         // use only for a new key
    public String encode();
    public static Context decode(String text);
}
```

## Behavior

| Operation | Rules |
|-----------|-------|
| `get` | Empty result means not found. Older versions are already removed. Never merges |
| `put` | Returns the new context, which can be used for the next update |
| `mergeAndSave` | Calls `merge`, then does one `put` with the result's context. Returns the new context. With a single value it stores nothing and returns the existing context |

- If `merge` throws an exception or returns null, the operation fails with `MergeFailedException` and nothing
  is stored.
- A version that arrives during `mergeAndSave` is not replaced and shows up in a later `get`.
- With an `OpenTelemetry` object, the library reports its own spans and merge counts and passes the trace ID to
  the load balancer. Without one, it reports nothing. See [telemetry.md](./telemetry.md).
- The library never retries by itself, because retrying a write can create a conflict.

## Errors

All extend the unchecked `DynamoException`, which carries the trace ID when one is available.

| Exception | Cause |
|-----------|-------|
| `InvalidRequestException` | HTTP 400 or 413 |
| `ReadFailedException` | `READ_FAILED` |
| `UnavailableException` | `UNAVAILABLE`, or the load balancer refused the connection |
| `WriteOutcomeUnknownException` | `WRITE_OUTCOME_UNKNOWN`, or the connection was lost after sending a write |
| `MergeFailedException` | The application's merge function failed |

## Example merge function

`SetMerge` keeps every item found in any version. A set is stored as UTF-8 text with one item per line, sorted
and without duplicates. Items cannot contain line breaks. `SetMerge.encode(Set<String>)` and
`SetMerge.decode(byte[])` convert values. Deleted items can come back after a merge (design §4).
