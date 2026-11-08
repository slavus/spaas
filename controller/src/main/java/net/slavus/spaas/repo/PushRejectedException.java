package net.slavus.spaas.repo;

public class PushRejectedException extends Exception {
    public PushRejectedException(String message) {
        super(message);
    }
}
