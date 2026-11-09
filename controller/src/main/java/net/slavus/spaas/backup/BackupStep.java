package net.slavus.spaas.backup;

/**
 * Jedan korak backupa. {@code kind} je jedan od lock|hook|stop|dump|copy|config|manifest|start|offsite|prune;
 * {@code shell} je bash isječak koji se izvodi unutar generirane skripte (koristi njezine varijable, npr.
 * {@code $SNAP}).
 */
public record BackupStep(String kind, String description, String shell) {}
