package net.slavus.spaas.sync;

import jakarta.enterprise.context.ApplicationScoped;

/** Monotono vrijeme za ograničenje poziva webhooka (zamjenjivo u testovima). */
@ApplicationScoped
public class WebhookClock {

    public long nanoTime() {
        return System.nanoTime();
    }
}
