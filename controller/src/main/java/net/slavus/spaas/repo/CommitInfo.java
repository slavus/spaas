package net.slavus.spaas.repo;

import java.time.Instant;
import java.util.List;

public record CommitInfo(String id, String shortId, String message, String author, Instant time, List<String> paths) {}
