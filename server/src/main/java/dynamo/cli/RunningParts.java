package dynamo.cli;

import java.util.List;

/** Components that were started together. */
record RunningParts(List<AutoCloseable> parts, List<Address> addresses) implements Running {
    static Running of(List<AutoCloseable> parts, Address... addresses) {
        return new RunningParts(parts, List.of(addresses));
    }

    /** Stops the parts in reverse order. A part that fails to stop does not keep the others running. */
    @Override
    public void close() {
        RuntimeException problem = null;
        for (AutoCloseable part : parts.reversed()) {
            try {
                part.close();
            } catch (Exception e) {
                if (problem == null) {
                    problem = new IllegalStateException("Could not stop everything: " + e, e);
                } else {
                    problem.addSuppressed(e);
                }
            }
        }
        if (problem != null) {
            throw problem;
        }
    }
}
