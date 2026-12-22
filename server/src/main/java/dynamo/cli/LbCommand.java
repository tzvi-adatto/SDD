package dynamo.cli;

import dynamo.lb.LoadBalancer;
import java.util.List;
import java.util.Set;

/** {@code bin/dynamo lb}: runs a load balancer. */
final class LbCommand implements Command {
    @Override
    public Set<String> options() {
        return Set.of("--data-dir", "--gateway");
    }

    @Override
    public Running start(Arguments arguments) throws Exception {
        LoadBalancer balancer = LoadBalancer.start(arguments.settings(), arguments.dataDir(null));
        return RunningParts.of(List.of(balancer), new Running.Address("load balancer", "http://" + balancer.address()));
    }
}
