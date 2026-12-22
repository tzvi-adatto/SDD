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
| `put` | Returns the new context, which can be used for the next update. With an out-of-date or empty context on an existing key, the value is kept as a concurrent version |
| `mergeAndSave` | Calls `merge`, then does one `put` with the result's context. Returns the new context. With a single value it stores nothing and returns the existing context |

- If `merge` throws an exception or returns null, the operation fails with `MergeFailedException` and nothing
  is stored.
- A version that arrives during `mergeAndSave` is not replaced and shows up in a later `get`.
- With an `OpenTelemetry` object, the library reports its own spans and merge counts and passes the trace ID to
  the load balancer. Without one, it reports nothing. See [telemetry.md](./telemetry.md).
- The library never retries by itself, because retrying a write can create a conflict. The application decides. There is
  one exception: if the connection closes before any answer to a `get`, Java's HTTP client may send the `get` again. It
  never does this for a `put`.
- A call waits at most 2 seconds for the load balancer. This is longer than the 500 ms request limit, so it ends a
  call only when the load balancer or the network has stopped answering.
- A `DynamoClient` and a `Context` can be shared by several threads.
- A client uses one load balancer address. If that load balancer is down, calls fail with `UnavailableException`.
- A `get` right after a `put` may return the previous value until the update has spread, normally within 1 second.
- **A `put` with the context of a `get` that returned several values replaces all of them.** Use `mergeAndSave` to keep
  their contents.
- An empty value is a normal value. It is not the same as "not found", which is an empty `Optional`.
- A saved context never expires. Writing with an old one creates a conflict instead of losing data.
- `merge` is called once per `mergeAndSave`. The order of the values can differ between calls, so the result must not
  depend on it.
- If the write inside `mergeAndSave` fails, its exception is passed on. After `WriteOutcomeUnknownException`, get the key
  again to see whether the merge was stored.

## What the application should do

| Result | Next step |
|--------|-----------|
| Success | Keep the returned context for the next update |
| Not found | Treat the key as missing, and write it with `Context.empty()`. If it does exist elsewhere, for example during a partition, both versions are kept |
| Several values | Use any of them for display, and call `mergeAndSave` before the next update |
| `InvalidRequestException` | Fix the request. Nothing was stored, and sending it again will fail again |
| `ReadFailedException` | Try again. Nothing was changed. After a read with a higher R, do not act on an older value instead |
| `UnavailableException` | Try again later with the same context. Nothing was stored |
| `WriteOutcomeUnknownException` | Get the key. If the new value is there, the write was stored. If not, it may still appear later, so writing again can create a conflict to merge |
| `MergeFailedException` | Fix the merge function or the stored value. Nothing was stored, and the conflict remains |

- **Removing data**: there is no `delete`. To remove an item from a value, put the value without it. A merge with an
  older version can bring the item back, and the application then removes it again.
- **Many writers on one key**: new versions can arrive during every `mergeAndSave`. Merge again when a later `get` shows a
  conflict. There is no limit on attempts.

## Requirements for applications

The library needs Java 25. Programs in other languages can use the [HTTP API](./http-api.md) directly. They must do
their own merging and follow the same rules. The load balancer checks key and value sizes, so the library does not.

## Errors

All extend the unchecked `DynamoException`, which carries the trace ID when one is available.

| Exception | Cause |
|-----------|-------|
| `InvalidRequestException` | HTTP 400 or 413, or text that `Context.decode` cannot read |
| `ReadFailedException` | `READ_FAILED`. Also, for a `get`: a lost connection, no answer within 2 seconds, or an answer the library cannot understand |
| `UnavailableException` | `UNAVAILABLE`, or no connection to the load balancer could be made |
| `WriteOutcomeUnknownException` | `WRITE_OUTCOME_UNKNOWN`. Also, after a write was sent: a lost connection, no answer within 2 seconds, or an answer the library cannot understand |
| `MergeFailedException` | The application's merge function failed |

## Example merge function

`SetMerge` keeps every item found in any version. A set is stored as UTF-8 text with one item per line, sorted
and without duplicates. Items cannot contain line breaks. `SetMerge.encode(Set<String>)` and
`SetMerge.decode(byte[])` convert values. Deleted items can come back after a merge (design §4).
An empty set is an empty value. `encode` rejects an item with a line break, and `decode` rejects text that is not valid
UTF-8, which makes `mergeAndSave` fail with `MergeFailedException`.
