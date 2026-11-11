package net.slavus.spaas.templates;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.NotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.TreeSet;
import net.slavus.spaas.change.RepoLock;
import net.slavus.spaas.compose.ComposeFile;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.ServiceName;

/**
 * Predlošci servisa: ugrađeni (samo S3 provider i imenik; ostali su u {@code catalog/}) (klasni resursi {@code templates/<id>/}) i oni iz repoa ({@code templates/<id>/} u
 * gitu). Predložak iz repoa nadjačava ugrađeni istog id-a, a repo može dodati i potpuno nove. Neispravan predložak
 * u repou nikad se tiho ne zamjenjuje ugrađenim: {@link #get} baca grešku, a {@link #list} ga prikazuje s greškom.
 *
 * <p>Redoslijed izvora: ugrađeni &lt; katalog &lt; vlastiti u repou. Predložak iz kataloga ({@link CatalogService})
 * nikad se ne čita izravno iz kataloga: vendora se u {@code templates/<id>/} (uz {@code .source.yml}), pa ga ovdje
 * vidimo kao predložak iz repoa.
 */
@ApplicationScoped
public class TemplateStore {

    /** Ugrađeni predlošci, redom kojim ih čarobnjak nudi. */
    public static final List<String> BUILTIN = List.of("garage", "openldap");

    /** Direktorij predložaka u repou. */
    public static final String DIR = "templates";

    /** Kontejner predloška za karticu u čarobnjaku. */
    public record Container(String name, String image, String backup) {}

    /**
     * Stavka popisa; {@code error} je postavljen ako je predložak iz repoa neispravan (tada su ostala polja prazna).
     * {@code catalog}, {@code version} i {@code status} (stable/draft) su iz {@code .source.yml} predloška
     * vendoranog iz kataloga; null za ugrađene i vlastite predloške. {@code backupHooks}: backup hookovi
     * ({@code pre: …}, {@code post: …}) koji se izvode kao root na nodeu.
     */
    public record Info(
            String id,
            String name,
            String description,
            int minMemoryMb,
            boolean exposed,
            List<Container> containers,
            boolean builtin,
            boolean inRepo,
            String error,
            String catalog,
            String version,
            String status,
            boolean requiresDomain,
            List<String> backupHooks) {}

    private final GitStore git;

    @Inject
    public TemplateStore(GitStore git) {
        this.git = git;
    }

    public List<Info> list() {
        TreeSet<String> extra = new TreeSet<>();
        for (String f : RepoLock.run(() -> git.list(DIR))) {
            if (ServiceName.isValid(f) && !BUILTIN.contains(f)) {
                extra.add(f);
            }
        }
        List<String> ids = new ArrayList<>(BUILTIN);
        ids.addAll(extra);
        List<Info> out = new ArrayList<>();
        for (String id : ids) {
            boolean builtin = BUILTIN.contains(id);
            boolean inRepo = true;
            CatalogIndex.Pin pin = pin(id);
            String catalog = pin == null ? null : pin.catalog();
            String version = pin == null ? null : pin.version();
            String status = pin == null ? null : pin.status();
            try {
                inRepo = repoFiles(id).isPresent();
                Template t = get(id);
                out.add(new Info(id, t.name(), t.description(), t.minMemoryMb(), t.expose() != null && !t.internal(),
                        containers(t), builtin, inRepo, null, catalog, version, status, t.requiresDomain(),
                        CatalogPolicy.hooks(t)));
            } catch (IllegalStateException e) {
                out.add(new Info(id, id, null, 0, false, List.of(), builtin, true, e.getMessage(), catalog, version,
                        status, false, List.of()));
            }
        }
        return out;
    }

    /** Predložak iz repoa ili, ako ga u repou nema, ugrađeni. */
    public Template get(String id) {
        if (!ServiceName.isValid(id)) {
            throw new NotFoundException("Nema predloška " + id);
        }
        Optional<byte[][]> repo = repoFiles(id);
        if (repo.isPresent()) {
            try {
                return Template.parse(id, repo.get()[0], repo.get()[1]);
            } catch (IllegalArgumentException e) {
                throw new IllegalStateException("Neispravan predložak " + DIR + "/" + id + "/template.yml: "
                        + e.getMessage(), e);
            }
        }
        if (!BUILTIN.contains(id)) {
            throw new NotFoundException("Nema predloška " + id);
        }
        return builtin(id);
    }

    public static Template builtin(String id) {
        if (!BUILTIN.contains(id)) {
            throw new IllegalArgumentException("Nije ugrađeni predložak: " + id);
        }
        return Template.parse(id, resource(id, "template.yml"), resource(id, "compose.yml"));
    }

    private static byte[] resource(String id, String file) {
        try (InputStream in = TemplateStore.class.getResourceAsStream("/" + DIR + "/" + id + "/" + file)) {
            if (in == null) {
                throw new IllegalStateException("Nedostaje ugrađeni predložak " + id + "/" + file);
            }
            return in.readAllBytes();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * Predložak vendoran iz kataloga kao nacrt ({@code status: draft} u {@code .source.yml}). Neispravan
     * {@code .source.yml} se smatra nacrtom (zatvoreno: podrijetlo se ne može provjeriti).
     */
    public boolean isDraft(String id) {
        if (!ServiceName.isValid(id)) return false;
        Optional<byte[]> b = sourceFile(id);
        if (b.isEmpty()) return false;
        try {
            return "draft".equals(CatalogIndex.Pin.parse(b.get()).status());
        } catch (RuntimeException e) {
            return true;
        }
    }

    /**
     * Predložak iz kataloga: u repou ima {@code .source.yml} (i kad nije ispravan), pa za njega vrijede pravila
     * {@link CatalogPolicy}.
     */
    public boolean fromCatalog(String id) {
        return ServiceName.isValid(id) && sourceFile(id).isPresent();
    }

    private Optional<byte[]> sourceFile(String id) {
        return RepoLock.run(() -> git.read(DIR + "/" + id + "/" + CatalogIndex.Pin.FILE));
    }

    /** Podrijetlo predloška vendoranog iz kataloga; null ako ga nema ili {@code .source.yml} nije ispravan. */
    private CatalogIndex.Pin pin(String id) {
        Optional<byte[]> b = sourceFile(id);
        if (b.isEmpty()) {
            return null;
        }
        try {
            return CatalogIndex.Pin.parse(b.get());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** {template.yml, compose.yml} iz repoa; prazno ako predloška u repou nema, greška ako mu jedna datoteka fali. */
    private Optional<byte[][]> repoFiles(String id) {
        String dir = DIR + "/" + id + "/";
        return RepoLock.run(() -> {
            Optional<byte[]> tpl = git.read(dir + "template.yml");
            Optional<byte[]> compose = git.read(dir + "compose.yml");
            if (tpl.isEmpty() && compose.isEmpty()) {
                return Optional.<byte[][]>empty();
            }
            if (tpl.isEmpty() || compose.isEmpty()) {
                throw new IllegalStateException("Neispravan predložak " + dir
                        + ": trebaju template.yml i compose.yml");
            }
            return Optional.of(new byte[][] {tpl.get(), compose.get()});
        });
    }

    private static List<Container> containers(Template t) {
        ComposeFile c = ComposeFile.parse(t.compose().getBytes(StandardCharsets.UTF_8));
        List<Container> out = new ArrayList<>();
        for (String name : c.containers()) {
            out.add(new Container(name, c.image(name), c.labels(name).get("spaas.backup")));
        }
        return out;
    }
}
