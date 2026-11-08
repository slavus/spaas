package net.slavus.spaas.caddy;

import static net.slavus.spaas.deploy.ComposeCmd.quote;

import java.time.Duration;
import net.slavus.spaas.deploy.DeployResult;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeExecutor;

/** Primjenjuje Caddyfile na edge nodeu: validira novu datoteku, pa tek onda zamjenjuje staru i reloada. */
public final class CaddyApplier {

    private static final Duration TIMEOUT = Duration.ofSeconds(60);

    public DeployResult apply(NodeExecutor edge, String basePath, byte[] caddyfile) {
        String conf = basePath + "/caddy/conf";
        String next = conf + "/Caddyfile.new";
        String current = conf + "/Caddyfile";
        String compose = "docker compose -f " + quote(basePath + "/caddy/compose.yml") + " exec -T caddy caddy ";
        StringBuilder log = new StringBuilder();

        try {
            edge.write(next, caddyfile, "0644");
        } catch (RuntimeException e) {
            return new DeployResult(false, log.toString(), e.getMessage());
        }

        String validate = compose + "validate --config /etc/caddy/Caddyfile.new --adapter caddyfile";
        ExecResult v = run(edge, validate, log);
        if (!v.ok()) {
            run(edge, "rm -f " + quote(next), log);
            return new DeployResult(false, log.toString(), "Caddyfile nije valjan: " + output(v));
        }

        ExecResult mv = run(edge, "mv " + quote(next) + " " + quote(current), log);
        if (!mv.ok()) {
            return new DeployResult(false, log.toString(), output(mv));
        }
        ExecResult reload = run(edge, compose + "reload --config /etc/caddy/Caddyfile --adapter caddyfile", log);
        if (!reload.ok()) {
            return new DeployResult(false, log.toString(), "Caddy reload nije uspio: " + output(reload));
        }
        return new DeployResult(true, log.toString(), "");
    }

    private static ExecResult run(NodeExecutor ex, String cmd, StringBuilder log) {
        ExecResult r = ex.exec(cmd, TIMEOUT);
        log.append("$ ").append(cmd).append('\n').append(r.stdout()).append(r.stderr());
        if (!log.isEmpty() && log.charAt(log.length() - 1) != '\n') {
            log.append('\n');
        }
        return r;
    }

    private static String output(ExecResult r) {
        String err = r.stderr().trim();
        return err.isEmpty() ? r.stdout().trim() : err;
    }
}
