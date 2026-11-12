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
import net.slavus.spaas.rbac.Access;

@Path("/api/jobs")
@Produces(MediaType.APPLICATION_JSON)
public class JobResource {

    @Inject
    JobService jobs;

    @Inject
    Access access;

    /**
     * {@code {id, title, status, steps:[{name,status,detail}], log, startedAt, finishedAt}}; nepoznat id i posao koji
     * korisnik ne vidi ({@link Access#canSeeJob}) su 404.
     */
    @net.slavus.spaas.rbac.AnyUser
    @GET
    @Path("/{id}")
    public Job.Snapshot get(@PathParam("id") String id) {
        return jobs.get(id).filter(access::canSeeJob).map(Job::snapshot).orElseThrow(NotFoundException::new);
    }
}
