package net.slavus.spaas.api;

import jakarta.inject.Inject;
import jakarta.ws.rs.DefaultValue;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import net.slavus.spaas.jobs.JobService;
import net.slavus.spaas.repo.CommitInfo;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.repo.ServiceName;

@Path("/api/history")
@Produces(MediaType.APPLICATION_JSON)
public class HistoryResource {

    private static final Pattern COMMIT_ID = Pattern.compile("^[0-9a-f]{7,40}$");
    private static final int MAX_LIMIT = 500;

    @Inject
    GitStore git;

    @Inject
    JobService jobs;

    @GET
    public Timeline list(@QueryParam("limit") @DefaultValue("50") int limit,
            @QueryParam("service") String service, @QueryParam("area") String area) {
        String prefix = null;
        if (service != null && !service.isBlank()) {
            ServiceName.validate(service);
            prefix = RepoPaths.serviceDir(service);
        } else if ("caddy".equals(area)) {
            // Postavke → Caddy: commiti koji mijenjaju Caddyfile ili caddy/conf/*
            prefix = "caddy";
        } else if (area != null && !area.isBlank()) {
            throw new IllegalArgumentException("Nepoznato područje povijesti: " + area);
        }
        List<RunningJob> running = jobs.running().stream()
                .map(s -> new RunningJob(s.id(), s.title(), s.startedAt()))
                .toList();
        return new Timeline(git.log(Math.max(1, Math.min(limit, MAX_LIMIT)), prefix), running);
    }

    /** Commiti (najnoviji prvi) i poslovi koji još traju. */
    public record Timeline(List<CommitInfo> commits, List<RunningJob> running) {}

    public record RunningJob(String jobId, String title, Instant startedAt) {}

    @GET
    @Path("/{id}")
    public Map<String, String> diff(@PathParam("id") String id) {
        if (!COMMIT_ID.matcher(id).matches()) {
            throw new IllegalArgumentException("Neispravan identifikator commita: " + id);
        }
        try {
            return Map.of("diff", git.diff(id));
        } catch (RuntimeException e) {
            throw new NotFoundException("Commit ne postoji: " + id);
        }
    }
}
