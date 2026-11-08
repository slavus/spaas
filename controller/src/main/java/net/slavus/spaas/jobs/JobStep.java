package net.slavus.spaas.jobs;

/** Jedan korak posla: počinje kao {@code running}, završava s {@link #ok} ili {@link #fail}. */
public final class JobStep {

    static final String RUNNING = "running";
    static final String OK = "ok";
    static final String FAILED = "failed";

    private final Job job;
    private final String name;
    private volatile String status = RUNNING;
    private volatile String detail = "";

    JobStep(Job job, String name) {
        this.job = job;
        this.name = name;
    }

    public String name() {
        return name;
    }

    public JobStep ok(String detail) {
        finish(OK, detail);
        job.log("✓ " + name + (isBlank(detail) ? "" : ": " + detail));
        return this;
    }

    public JobStep fail(String error) {
        finish(FAILED, error);
        job.log("✗ " + name + (isBlank(error) ? "" : ": " + error));
        return this;
    }

    String status() {
        return status;
    }

    String detail() {
        return detail;
    }

    private void finish(String newStatus, String text) {
        this.detail = text == null ? "" : text;
        this.status = newStatus;
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }
}
