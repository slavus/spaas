package net.slavus.spaas.dev;

import net.slavus.spaas.Mappers;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import net.slavus.spaas.node.ExecResult;

/**
 * Samo za {@code quarkus:dev}: izmišljen node s compose projektom {@code blog_site} (Ghost i MySQL, port 8080 na
 * svim adresama), starim Caddyjem u projektu {@code proxy} i jednim samostalnim kontejnerom. Odgovara na
 * naredbe otkrivanja, {@code docker compose config} i provjeru domena, pa otkrivanje, preuzimanje,
 * preuzimanje Caddyja i usklađivanje u dev načinu daju uvjerljive rezultate. Domena koja počinje s
 * {@code pada.} ne prolazi provjeru, pa se tako vidi povratak.
 */
final class DevFakeNode {

    private static final ObjectMapper JSON = Mappers.json();

    static final String BLOG_DIR = "/opt/blog";
    static final String PROXY_DIR = "/opt/proxy";

    private static final String BLOG_COMPOSE = """
            services:
              web:
                image: ghost:5-alpine
                restart: unless-stopped
                ports:
                  - "8080:2368"
                environment:
                  url: https://blog.example.com
                  database__client: mysql
                  database__connection__host: db
                  database__connection__user: root
                  database__connection__password: ${DB_PASSWORD}
                volumes:
                  - ghost:/var/lib/ghost/content
                networks: [default, web]
                depends_on: [db]
              db:
                image: mysql:8.0
                restart: unless-stopped
                environment:
                  MYSQL_ROOT_PASSWORD: ${DB_PASSWORD}
                volumes:
                  - db:/var/lib/mysql
            volumes:
              ghost: {}
              db: {}
            networks:
              web:
                external: true
            """;

    private static final String BLOG_ENV = """
            DB_PASSWORD=dev-tajna-123
            MAIL_FROM=Blog's mailer
            """;

    private static final String PROXY_COMPOSE = """
            services:
              caddy:
                image: caddy:2.8
                restart: unless-stopped
                ports: ["80:80", "443:443"]
                volumes:
                  - ./Caddyfile:/etc/caddy/Caddyfile:ro
                  - caddy_data:/data
                networks: [web]
            volumes:
              caddy_data: {}
            networks:
              web:
                external: true
            """;

    private static final String CADDYFILE = """
            {
            	email admin@example.com
            }

            blog.example.com {
            	reverse_proxy blog_site-web-1:2368
            }

            wiki.example.com {
            	reverse_proxy 10.0.0.12:3000
            }
            """;

    private record Ctr(String id, String name, String project, String service, String image, String state,
            List<String> ports, List<String[]> mounts, List<String> networks) {}

    private static final List<Ctr> CONTAINERS = List.of(
            new Ctr("c0ffee01", "blog_site-web-1", "blog_site", "web", "ghost:5-alpine", "running", List.of("8080/2368"),
                    List.<String[]>of(new String[] {"volume", "blog_site_ghost", "/var/lib/ghost/content"}),
                    List.of("blog_site_default", "web")),
            new Ctr("c0ffee02", "blog_site-db-1", "blog_site", "db", "mysql:8.0", "running", List.of(),
                    List.<String[]>of(new String[] {"volume", "blog_site_db", "/var/lib/mysql"}),
                    List.of("blog_site_default")),
            new Ctr("c0ffee03", "proxy-caddy-1", "proxy", "caddy", "caddy:2.8", "running",
                    List.of("80/80", "443/443"),
                    List.<String[]>of(new String[] {"bind", PROXY_DIR + "/Caddyfile", "/etc/caddy/Caddyfile"},
                            new String[] {"volume", "proxy_caddy_data", "/data"}),
                    List.of("web")),
            new Ctr("c0ffee04", "watchtower", null, null, "containrrr/watchtower:1.7", "running", List.of(),
                    List.<String[]>of(new String[] {"bind", "/var/run/docker.sock", "/var/run/docker.sock"}),
                    List.of("bridge")));

    private DevFakeNode() {}

    /** Datoteke koje otkrivanje i preuzimanje čitaju s noda. */
    static Map<String, byte[]> seed(Map<String, byte[]> files) {
        files.put(BLOG_DIR + "/docker-compose.yml", bytes(BLOG_COMPOSE));
        files.put(BLOG_DIR + "/.env", bytes(BLOG_ENV));
        files.put(PROXY_DIR + "/docker-compose.yml", bytes(PROXY_COMPOSE));
        files.put(PROXY_DIR + "/Caddyfile", bytes(CADDYFILE));
        return files;
    }

    /** Odgovor na naredbu otkrivanja ili prazno ako naredba nije poznata. */
    static Optional<ExecResult> respond(String command, Map<String, byte[]> files) {
        String out = null;
        if (command.startsWith("test -d ") && files.containsKey(command.substring("test -d ".length()).trim())) {
            return Optional.of(new ExecResult(1, "", ""));
        }
        if (command.equals("cat /etc/os-release")) {
            out = "PRETTY_NAME=\"Debian GNU/Linux 12 (bookworm)\"\nID=debian\nVERSION_ID=\"12\"\n";
        } else if (command.startsWith("docker version --format '{{json .}}'")) {
            out = "{\"Client\":{\"Version\":\"27.3.1\"},\"Server\":{\"Version\":\"27.3.1\"}}";
        } else if (command.equals("docker compose ls --all --format json")) {
            out = "[{\"Name\":\"blog_site\",\"Status\":\"running(2)\",\"ConfigFiles\":\"" + BLOG_DIR
                    + "/docker-compose.yml\"},{\"Name\":\"proxy\",\"Status\":\"running(1)\",\"ConfigFiles\":\""
                    + PROXY_DIR + "/docker-compose.yml\"}]";
        } else if (command.startsWith("docker ps -a --no-trunc")) {
            StringBuilder sb = new StringBuilder();
            CONTAINERS.forEach(c -> sb.append("{\"ID\":\"").append(c.id()).append("\"}\n"));
            out = sb.toString();
        } else if (command.startsWith("docker inspect ")) {
            out = inspect(List.of(command.substring("docker inspect ".length()).trim().split("\\s+")));
        } else if (command.startsWith("docker volume ls")) {
            out = "{\"Name\":\"blog_site_ghost\"}\n{\"Name\":\"blog_site_db\"}\n{\"Name\":\"proxy_caddy_data\"}\n";
        } else if (command.startsWith("sshd -T")) {
            out = "port 22\npermitrootlogin yes\npasswordauthentication yes\n";
        } else if (command.startsWith("cat ~/.ssh/authorized_keys")) {
            out = "3\n";
        } else if (command.startsWith("df -B1")) {
            out = "Mounted on        Avail         Size\n/          42949672960 85899345920\n";
        } else if (command.startsWith("ufw status")) {
            out = "";
        } else if (command.contains(" logs --no-color --tail ")) {
            out = """
                    web-1  | [2026-11-09 00:41:02] INFO Ghost is running in production...
                    web-1  | [2026-11-09 00:41:02] INFO Your site is now available on https://blog.example.com/
                    web-1  | [2026-11-09 00:41:05] INFO "GET /" 200 48ms
                    db-1   | 2026-11-09T00:40:58.112Z 0 [System] [MY-010931] [Server] /usr/sbin/mysqld: ready for connections.
                    """;
        } else if (command.startsWith("curl ")) {
            // domena "pada.*" nikad ne odgovori, za prikaz povratka (rolled-back) u dev načinu
            out = command.contains("https://pada.") ? "502" : "200";
        } else if (command.endsWith(" config --no-interpolate")) {
            // spojeni compose: u dev načinu samo prva -f datoteka
            List<String> args = DevNodeExecutors.split(command);
            int f = args.indexOf("-f");
            byte[] compose = f >= 0 && f + 1 < args.size() ? files.get(args.get(f + 1)) : null;
            if (compose != null) {
                out = new String(compose, StandardCharsets.UTF_8);
            }
        }
        return Optional.ofNullable(out).map(o -> new ExecResult(0, o, ""));
    }

    private static String inspect(List<String> ids) {
        ArrayNode arr = JSON.createArrayNode();
        for (Ctr c : CONTAINERS) {
            if (!ids.contains(c.id())) {
                continue;
            }
            ObjectNode n = arr.addObject();
            n.put("Id", c.id());
            n.put("Name", "/" + c.name());
            ObjectNode cfg = n.putObject("Config");
            cfg.put("Image", c.image());
            ObjectNode labels = cfg.putObject("Labels");
            if (c.project() != null) {
                String dir = c.project().equals("blog_site") ? BLOG_DIR : PROXY_DIR;
                labels.put("com.docker.compose.project", c.project());
                labels.put("com.docker.compose.service", c.service());
                labels.put("com.docker.compose.project.working_dir", dir);
                labels.put("com.docker.compose.project.config_files", dir + "/docker-compose.yml");
            }
            n.putObject("State").put("Status", c.state());
            ArrayNode mounts = n.putArray("Mounts");
            for (String[] m : c.mounts()) {
                ObjectNode mo = mounts.addObject();
                mo.put("Type", m[0]);
                if (m[0].equals("volume")) {
                    mo.put("Name", m[1]);
                    mo.put("Source", "/var/lib/docker/volumes/" + m[1] + "/_data");
                } else {
                    mo.put("Source", m[1]);
                }
                mo.put("Destination", m[2]);
            }
            ObjectNode ns = n.putObject("NetworkSettings");
            ObjectNode ports = ns.putObject("Ports");
            for (String p : c.ports()) {
                String[] hp = p.split("/");
                ports.putArray(hp[1] + "/tcp").addObject().put("HostIp", "0.0.0.0").put("HostPort", hp[0]);
            }
            ObjectNode nets = ns.putObject("Networks");
            c.networks().forEach(net -> nets.putObject(net));
        }
        return arr.toString();
    }

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }
}
