package net.slavus.spaas.repo;

import java.util.List;

public record SyncResult(String oldHead, String newHead, boolean fastForwarded, boolean diverged, List<String> changedPaths) {}
