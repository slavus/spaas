package net.slavus.spaas;

import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import org.eclipse.microprofile.config.ConfigProvider;
import org.jboss.logging.Logger;

/** Neispravan {@code spaas.images.prefix} ruši start kontrolera (glasno, prije ikakve instalacije na nodeu). */
@ApplicationScoped
class ImagePrefixCheck {

    private static final Logger LOG = Logger.getLogger(ImagePrefixCheck.class);

    void onStart(@Observes StartupEvent e) {
        LOG.infof("Imageovi spaasa iz %s", SpaasImages.validateAtStartup(ConfigProvider.getConfig()));
    }
}
