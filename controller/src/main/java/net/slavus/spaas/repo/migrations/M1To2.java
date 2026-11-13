package net.slavus.spaas.repo.migrations;

import net.slavus.spaas.repo.MigrationContext;
import net.slavus.spaas.repo.RepoFormat;
import net.slavus.spaas.repo.RepoMigration;
import net.slavus.spaas.repo.RepoPaths;

/**
 * Format 1 → 2 (plan 9): {@code formatVersion: 2} u {@code cluster.yml}, a {@code nodes/<n>.yml} bez načina rada
 * dobiva izričit {@code mode: ssh} (prije agent načina bez polja je značilo SSH). Ostala polja i komentari ostaju.
 */
public final class M1To2 implements RepoMigration {

    private static final String NODES = "nodes/";

    @Override
    public int from() {
        return 1;
    }

    @Override
    public String title() {
        return "formatVersion i izričit način rada noda (mode: ssh)";
    }

    @Override
    public void apply(MigrationContext ctx) {
        for (String path : ctx.list(NODES)) {
            String name = path.substring(NODES.length());
            if (name.contains("/") || !name.endsWith(".yml")) continue;
            byte[] node = ctx.read(path).orElseThrow();
            try {
                if (TopLevelYaml.get(node, "mode") == null) ctx.write(path, TopLevelYaml.set(node, "mode", "ssh"));
            } catch (IllegalArgumentException e) {
                throw new IllegalStateException(path + ": " + e.getMessage(), e);
            }
        }
        byte[] cluster = ctx.read(RepoPaths.clusterYml())
                .orElseThrow(() -> new IllegalStateException("repo nema " + RepoPaths.clusterYml()));
        ctx.write(RepoPaths.clusterYml(), TopLevelYaml.set(cluster, RepoFormat.FIELD, 2));
    }
}
