package dynamo.cli;

import dynamo.node.StorageNode;
import java.util.List;
import java.util.Set;

/** {@code bin/dynamo node}: runs one storage node. */
final class NodeCommand implements Command {
    @Override
    public Set<String> options() {
        return Set.of("--data-dir", "--gateway", "--failure-domain");
    }

    @Override
    public Running start(Arguments arguments) throws Exception {
        StorageNode node = StorageNode.start(arguments.settings(), arguments.dataDir(null),
                arguments.get("--failure-domain").orElse(null));
        return RunningParts.of(List.of(node), address(node));
    }

    static Running.Address address(StorageNode node) {
        return new Running.Address("node", node.nodeId() + " " + node.address());
    }
}
