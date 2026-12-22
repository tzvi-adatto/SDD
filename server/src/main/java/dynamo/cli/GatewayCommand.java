package dynamo.cli;

import dynamo.gateway.Gateway;
import java.util.List;
import java.util.Set;

/** {@code bin/dynamo gateway}: runs the gateway. */
final class GatewayCommand implements Command {
    @Override
    public Set<String> options() {
        return Set.of("--data-dir");
    }

    @Override
    public Running start(Arguments arguments) throws Exception {
        Gateway gateway = Gateway.start(arguments.settings(), arguments.dataDir(null));
        return RunningParts.of(List.of(gateway), new Running.Address("gateway", gateway.address().toString()));
    }
}
