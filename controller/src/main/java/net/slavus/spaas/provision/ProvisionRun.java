package net.slavus.spaas.provision;

import net.slavus.spaas.jobs.Job;
import net.slavus.spaas.repo.NodeConfig;

/** Stanje jednog posla pripreme noda (dijele ga {@link ProvisionService} i {@link ProvisionSteps}). */
final class ProvisionRun {

    final Job job;
    final String name;
    final String user;
    NodeConfig node;
    DistroProbe.Result probe;
    /** {@code nodes/<n>.yml} je u gitu (nakon faze COMMIT ili pri nastavku). */
    boolean committed;
    ProvisionService.Phase current = ProvisionService.Phase.ACCESS;

    ProvisionRun(Job job, NodeConfig node, String user, boolean committed) {
        this.job = job;
        this.name = node.name();
        this.node = node;
        this.user = user;
        this.committed = committed;
    }
}
