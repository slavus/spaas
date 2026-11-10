package net.slavus.spaas.api.dto;

import java.util.List;
import java.util.Map;
import net.slavus.spaas.backup.BackupStatusService;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.secrets.EnvEntry;

/**
 * Za tajne je {@code env[].value} uvijek null. {@code sources} su kopije izvornih compose datoteka preuzetog
 * servisa (ključ je ime iz {@code adoption.composeFiles}); za servis bez preuzimanja je prazan.
 *
 * <p>Pregled: {@code caddySnippet} je dio Caddyfilea servisa (null bez rute); {@code diskTree} su samo putanje
 * unutar direktorija servisa (nikad sadržaj ni veličine, {@code .env} je samo putanja); {@code lastBackup} je zadnji
 * pokušaj backupa (null dok ga nije bilo); {@code drift} je razlika gita i noda (null kad je usklađeno);
 * {@code appYml} je app.yml kakav je u gitu (bez tajni), za prikaz samo za čitanje.
 *
 * <p>{@code env[].comment} i {@code envFooter} (komentari na kraju .env-a) dolaze s maskiranim vrijednostima tajni
 * ({@code #KLJUČ=••••}).
 *
 * <p>{@code unappliedCommit}: commit spremljen s „Samo commitaj“ koji još nije primijenjen (null kad ga nema); tada je
 * {@code drift} očekivan i GUI nudi „Primijeni“ umjesto prihvaćanja stanja noda.
 */
public record ServiceDetail(ServiceSpec spec, String compose, List<EnvEntry> env, String head,
        Map<String, String> sources, String caddySnippet, List<String> diskTree, BackupStatusService.LastBackup lastBackup,
        DriftInfo drift, String appYml, String envFooter, String unappliedCommit) {

    public record DriftInfo(String diff) {}
}
