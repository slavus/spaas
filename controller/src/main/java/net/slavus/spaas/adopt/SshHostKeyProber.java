package net.slavus.spaas.adopt;

import jakarta.enterprise.context.ApplicationScoped;
import net.slavus.spaas.node.SshNodeExecutor;

@ApplicationScoped
public class SshHostKeyProber implements HostKeyProber {

    @Override
    public String probe(String address, int port) {
        return SshNodeExecutor.probeHostKey(address, port);
    }
}
