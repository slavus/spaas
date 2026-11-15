package net.slavus.spaas.attention;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.ArrayList;
import java.util.List;
import net.slavus.spaas.backup.BackupStatusService;
import net.slavus.spaas.change.Attention;
import net.slavus.spaas.change.MoveRuns;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.upgrade.KeptDirs;
import net.slavus.spaas.upgrade.UpgradeRuns;

/**
 * Pažnja servisa ({@code ServiceSummary.attention} i izvor {@code service} u {@link AttentionFeed}): upozorenja
 * backupa (samo upravljani servis), prekinute ili neuspjele nadogradnje (pad kontrolera usred posla), stari
 * direktoriji koji se ne brišu, prekinuta premještanja, ruta koja čeka uspješan postInstall i isporuka
 * certifikata ({@code cert-*}).
 */
@ApplicationScoped
public class ServiceAttention {

    @Inject
    BackupStatusService backupStatus;

    @Inject
    UpgradeRuns upgradeRuns;

    @Inject
    KeptDirs keptDirs;

    @Inject
    MoveRuns moveRuns;

    @Inject
    net.slavus.spaas.change.PostInstallPending postInstall;

    @Inject
    net.slavus.spaas.tls.CertDeliveryService certs;

    public List<Attention> issues(String name, ServiceSpec spec) {
        List<Attention> out = new ArrayList<>();
        if (spec.isManaged()) {
            backupStatus.issues(name).forEach(i -> out.add(new Attention(i.kind(), i.severity(), i.message(),
                    i.ref())));
        }
        out.addAll(upgradeRuns.issues(name));
        out.addAll(keptDirs.issues(name));
        out.addAll(moveRuns.issues(name));
        if (certs != null) {
            out.addAll(certs.issues(name));
        }
        // ruta čeka postInstall; ako je domena ipak postavljena ručno (Postavke), čekanje više ne vrijedi
        if (spec.domain() == null) {
            out.addAll(postInstall.issues(name));
        }
        return out;
    }
}
