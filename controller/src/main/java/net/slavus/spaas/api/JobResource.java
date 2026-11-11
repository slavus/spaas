package net.slavus.spaas.api;

import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import net.slavus.spaas.jobs.Job;
import net.slavus.spaas.jobs.JobService;

@Path("/api/jobs")
@Produces(MediaType.APPLICATION_JSON)
public class JobResource {

    @Inject
    JobService jobs;

    /** {@code {id, title, status, steps:[{name,status,detail}], log, startedAt, finishedAt}}; nepoznat id je 404. */
    @net.slavus.spaas.rbac.AnyUser
    @GET
    @Path("/{id}")
    public Job.Snapshot get(@PathParam("id") String id) {
        return jobs.get(id).map(Job::snapshot).orElseThrow(NotFoundException::new);
    }
}
