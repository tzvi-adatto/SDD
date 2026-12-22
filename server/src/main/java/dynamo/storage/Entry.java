package dynamo.storage;

import dynamo.ring.Key;
import dynamo.versioning.VersionSet;

/**
 * A key with the versions stored for it.
 *
 * @param key the key
 * @param versions its versions
 */
public record Entry(Key key, VersionSet versions) {}
