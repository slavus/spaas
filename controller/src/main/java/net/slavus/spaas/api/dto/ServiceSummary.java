package net.slavus.spaas.api.dto;

import java.util.List;
import net.slavus.spaas.deploy.ContainerStatusCache;
import net.slavus.spaas.upgrade.UpgradeCheckService;

/**
 * {@code state}: ok | drift | apply-failed | not-applied („Samo commitaj“: commitano, nije primijenjeno).
 * {@code attention}: upozorenja za GUI s vrstom i težinom ({@link net.slavus.spaas.change.Attention}: backup,
 * nadogradnja, nova glavna verzija Postgresa, stari direktoriji, premještanje). {@code exposed}: kontejner izložen preko Caddyja (null za interni servis);
 * {@code adoption}: managed | unmanaged | converting (topologija na Pregledu). {@code backupMode}: način backupa iz
 * {@code app.yml} (null = zadani). {@code backupState}: ok | running | failed | none, {@code backupProgress}
 * postotak dok backup traje (null kad nije poznat). {@code running}: kontejneri koji rade, iz predmemorije koja se
 * osvježava u pozadini (null dok nije poznato). {@code upgrade}: najnovija verzija iz predmemorije tagova
 * ({@code {container, tag, kind}}, null kad je nema ili servis nije usklađen). {@code busy}: razlog zauzeća servisa
 * dugotrajnim poslom (npr. „nadogradnja u tijeku“), null kad nije zauzet. {@code labels}: oznake iz {@code app.yml}
 * (tim je {@code labels.tim}), {@code internal}: interni servis (bez domene i javnog porta).
 */
public record ServiceSummary(String name, String node, String domain, String state, List<ContainerInfo> containers,
        List<net.slavus.spaas.change.Attention> attention, String exposed, String adoption, String backupMode, String backupState,
        Integer backupProgress, ContainerStatusCache.Running running, UpgradeCheckService.UpgradeHint upgrade,
        String busy, java.util.Map<String, String> labels, boolean internal) {}
