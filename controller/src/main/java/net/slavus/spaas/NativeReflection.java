package net.slavus.spaas;

import io.quarkus.runtime.annotations.RegisterForReflection;
import net.slavus.spaas.adopt.FirewallAudit;
import net.slavus.spaas.adopt.NodeHardening;
import net.slavus.spaas.api.dto.ContainerInfo;
import net.slavus.spaas.api.dto.ImportRequest;
import net.slavus.spaas.api.dto.ImportResponse;
import net.slavus.spaas.api.dto.SaveRequest;
import net.slavus.spaas.api.dto.SaveResponse;
import net.slavus.spaas.api.dto.ServiceDetail;
import net.slavus.spaas.api.dto.ServiceSummary;
import net.slavus.spaas.auth.AuthResource;
import net.slavus.spaas.change.ServiceSettings;
import net.slavus.spaas.compose.Violation;
import net.slavus.spaas.drift.Drift;
import net.slavus.spaas.osupdate.NodeUpdateJob;
import net.slavus.spaas.osupdate.OsUpdateStatusService;
import net.slavus.spaas.osupdate.OsUpdateStatus;
import net.slavus.spaas.osupdate.RebootPolicy;
import net.slavus.spaas.provision.Profile;
import net.slavus.spaas.provision.ProfileStore;
import net.slavus.spaas.repo.ClusterConfig;
import net.slavus.spaas.repo.CommitInfo;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.secrets.EnvEntry;

/**
 * Tipovi koje Jackson čita i piše refleksijom izvan onoga što Quarkus REST sam registrira (YAML repoa kroz
 * {@code RepoYaml}, ugniježđeni tipovi DTO-ova) i JCA provider za Ed25519. Bez ovoga ih native image ne vidi.
 */
@RegisterForReflection(targets = {
    net.slavus.spaas.api.ServiceTlsResource.Cert.class,
    net.slavus.spaas.api.ServiceTlsResource.View.class,
    ClusterConfig.class,
    ClusterConfig.TlsMode.class,
    ClusterConfig.Network.class,
    ClusterConfig.CaddyMode.class,
    ClusterConfig.CaddyState.class,
    ClusterConfig.Swarm.class,
    ClusterConfig.NetworkMigration.class,
    net.slavus.spaas.net.NetworkSwitchService.SwitchRequest.class,
    net.slavus.spaas.net.NetworkSwitchService.ResumeRequest.class,
    net.slavus.spaas.net.NetworkSwitchService.Started.class,
    net.slavus.spaas.net.NetworkSwitchService.Status.class,
    net.slavus.spaas.system.SelfUpgradeService.Options.class,
    net.slavus.spaas.system.SelfUpgradeService.Overview.class,
    net.slavus.spaas.system.SelfUpgradeService.Blocker.class,
    net.slavus.spaas.system.SelfUpgradeService.Plan.class,
    net.slavus.spaas.system.SelfUpgradeMarker.Marker.class,
    net.slavus.spaas.api.SystemResource.SelfUpgradeRequest.class,
    net.slavus.spaas.net.NetworkPreflight.Preflight.class,
    net.slavus.spaas.net.NetworkPreflight.Problem.class,
    net.slavus.spaas.net.NetworkPreflight.NodePlan.class,
    NodeConfig.class,
    NodeConfig.Mode.class,
    ServiceSpec.class,
    ServiceSpec.Expose.class,
    ServiceSpec.Backup.class,
    ServiceSpec.Keep.class,
    Profile.class,
    Profile.Packages.class,
    Profile.Firewall.class,
    Profile.Fail2ban.class,
    Profile.Jail.class,
    Profile.Zram.class,
    Profile.FileSpec.class,
    ProfileStore.Violation.class,
    EnvEntry.class,
    // audit log: stranica pregleda (generički tip u odgovoru /api/audit) i rezultat provjere lanca
    net.slavus.spaas.auth.AuditEntry.class,
    net.slavus.spaas.auth.Audit.Page.class,
    net.slavus.spaas.api.AuditResource.Verify.class,
    // korisnici i uloge: ugniježđeni tipovi odgovora (dodjela s opsegom kao tekst) i tijela s popisima
    net.slavus.spaas.api.UserResource.UserView.class,
    net.slavus.spaas.api.AccessResource.AccessRow.class,
    net.slavus.spaas.api.ServiceResource.RevealRequest.class,
    net.slavus.spaas.api.AccessResource.GrantRequest.class,
    net.slavus.spaas.api.AccessResource.UserOption.class,
    net.slavus.spaas.api.AccessResource.RoleOption.class,
    net.slavus.spaas.api.AccessResource.Options.class,
    net.slavus.spaas.api.AccessResource.CommitResult.class,
    net.slavus.spaas.api.UserResource.AssignmentRequest.class,
    // SSH ključ korisnika za nodeove (tijelo PUT /api/auth/ssh-key i /api/users/{u}/ssh-key)
    net.slavus.spaas.auth.AuthResource.SshKeyRequest.class,
    net.slavus.spaas.rbac.Grants.Grant.class,
    net.slavus.spaas.rbac.Scope.Cluster.class,
    net.slavus.spaas.rbac.Scope.Service.class,
    net.slavus.spaas.rbac.Scope.Label.class,
    net.slavus.spaas.api.RbacResource.RoleView.class,
    net.slavus.spaas.api.RbacResource.PermView.class,
    net.slavus.spaas.api.RbacResource.RoleRequest.class,
    // Postavke → LDAP: postavke (s internim servisom i mapiranjima grupa), testovi i sinkronizacija
    net.slavus.spaas.api.LdapResource.SettingsDto.class,
    net.slavus.spaas.api.LdapResource.GroupDto.class,
    net.slavus.spaas.api.LdapResource.View.class,
    net.slavus.spaas.api.LdapResource.SaveRequest.class,
    net.slavus.spaas.api.LdapResource.TestRequest.class,
    net.slavus.spaas.api.LdapResource.TestUserRequest.class,
    net.slavus.spaas.api.LdapResource.TestUserResult.class,
    net.slavus.spaas.api.LdapResource.SyncRequest.class,
    net.slavus.spaas.ldap.LdapSync.SyncResult.class,
    // Postavke → Tajne: ugniježđeni tipovi odgovora GET /api/secrets (popis datoteka i primatelja)
    net.slavus.spaas.secrets.SecretsInventory.SecretFile.class,
    net.slavus.spaas.secrets.SecretsInventory.RecipientsState.class,
    net.slavus.spaas.secrets.RecipientsFile.Entry.class,
    net.slavus.spaas.secrets.RecipientsFile.Kind.class,
    // vanjske rute i WireGuard peerovi izvan klastera (routes/*.yml, wireguard/external/*.yml) i odgovori /api/routes
    net.slavus.spaas.routes.ExternalRoute.class,
    net.slavus.spaas.routes.ExternalRoute.Via.class,
    net.slavus.spaas.routes.ExternalRoute.BasicAuth.class,
    net.slavus.spaas.wg.ExternalPeer.class,
    net.slavus.spaas.routes.ExternalRouteService.RouteRequest.class,
    net.slavus.spaas.routes.ExternalRouteService.BasicAuthRequest.class,
    net.slavus.spaas.routes.ExternalRouteService.PeerRequest.class,
    net.slavus.spaas.routes.ExternalRouteService.PeerSaved.class,
    net.slavus.spaas.routes.ExternalRouteService.Saved.class,
    net.slavus.spaas.routes.ExternalRouteService.Probe.class,
    // Postavke → Klaster (plan 9, Task 4)
    net.slavus.spaas.change.ClusterSettingsService.ClusterSettingsView.class,
    net.slavus.spaas.change.ClusterSettingsService.NodeRuntime.class,
    net.slavus.spaas.change.ClusterSettingsService.GitInfo.class,
    net.slavus.spaas.change.ClusterSettingsService.SettingsRequest.class,
    net.slavus.spaas.change.ClusterSettingsService.Warning.class,
    net.slavus.spaas.change.ClusterSettingsService.Saved.class,
    net.slavus.spaas.change.ClusterSettingsService.DnsRequest.class,
    net.slavus.spaas.change.ClusterSettingsService.DnsSaved.class,
    net.slavus.spaas.change.ClusterSettingsService.RemoteProbe.class,
    net.slavus.spaas.change.ClusterSettingsService.RemoteRequest.class,
    net.slavus.spaas.api.ClusterSettingsResource.ProbeRequest.class,
    net.slavus.spaas.caddy.DnsProviders.Provider.class,
    // čarobnjak postavljanja (plan 9, Task 11)
    net.slavus.spaas.setup.SetupService.SetupInfo.class,
    net.slavus.spaas.setup.SetupService.DnsProviderInfo.class,
    net.slavus.spaas.setup.SetupService.RepoProbeRequest.class,
    net.slavus.spaas.setup.SetupService.RepoProbe.class,
    net.slavus.spaas.setup.SetupService.SetupRequest.class,
    net.slavus.spaas.setup.SetupService.SetupDone.class,
    ClusterConfig.GitSettings.class,
    // L4 rute (Task 11b): app.yml l4, stanje imagea Caddyja i L4 slušatelji u pregledu ruta
    ServiceSpec.L4.class,
    net.slavus.spaas.caddy.CaddyImageUpgrade.Status.class,
    net.slavus.spaas.api.RouteResource.L4View.class,
    net.slavus.spaas.api.RouteResource.JobStarted.class,
    // vrijednost mape u odgovoru GET /api/services/{n}/env-history
    net.slavus.spaas.secrets.EnvHistory.KeyChange.class,
    // predlošci servisa: template.yml se čita Jacksonom, a Template i popis idu u odgovor
    net.slavus.spaas.templates.Template.class,
    net.slavus.spaas.templates.Template.Expose.class,
    net.slavus.spaas.templates.Template.Backup.class,
    net.slavus.spaas.templates.Template.PostInstall.class,
    net.slavus.spaas.templates.TemplateStore.Info.class,
    net.slavus.spaas.templates.TemplateStore.Container.class,
    // katalozi predložaka: izvori u cluster.yml, index.yml/.source.yml (Jackson) i odgovori API-ja
    net.slavus.spaas.templates.CatalogSource.class,
    net.slavus.spaas.templates.CatalogIndex.Pin.class,
    net.slavus.spaas.templates.CatalogService.SourceView.class,
    net.slavus.spaas.templates.CatalogService.EntryView.class,
    net.slavus.spaas.templates.CatalogService.Diff.class,
    net.slavus.spaas.api.TemplateResource.SourceRequest.class,
    net.slavus.spaas.api.TemplateResource.VendorRequest.class,
    net.slavus.spaas.api.TemplateResource.PinRequest.class,
    // tolerantno čitanje unosa catalogs u cluster.yml (Jackson instancira deserializer)
    net.slavus.spaas.templates.CatalogSource.Lenient.class,
    // registryji u cluster.yml i odgovori nadogradnji (predmemorija tagova, opcije, oznaka u popisu servisa)
    ClusterConfig.Registry.class,
    net.slavus.spaas.upgrade.RegistryCredentials.RegistryView.class,
    net.slavus.spaas.upgrade.TagScheme.Candidate.class,
    net.slavus.spaas.upgrade.TagScheme.Kind.class,
    net.slavus.spaas.upgrade.UpgradeCheckService.Options.class,
    net.slavus.spaas.upgrade.UpgradeCheckService.ContainerOptions.class,
    net.slavus.spaas.upgrade.UpgradeCheckService.UpgradeHint.class,
    net.slavus.spaas.api.UpgradeResource.RegistryRequest.class,
    net.slavus.spaas.api.UpgradeResource.UpgradeRequest.class,
    net.slavus.spaas.upgrade.UpgradePlan.class,
    net.slavus.spaas.upgrade.RollbackPlan.class,
    net.slavus.spaas.change.ServiceMove.MoveOptions.class,
    net.slavus.spaas.change.ServiceMove.Candidate.class,
    net.slavus.spaas.api.ServiceResource.MoveRequest.class,
    net.slavus.spaas.api.HistoryResource.RollbackRequest.class,
    net.slavus.spaas.api.dto.ServiceDetail.ActiveJob.class,
    CommitInfo.class,
    // plan 9 (NativeReflectionCoverageTest): ugniježđeni tipovi YAML-a repoa i odgovora koji nisu bili navedeni
    ClusterConfig.BackupTarget.class,
    NodeConfig.Os.class,
    NodeConfig.Hw.class,
    ServiceSpec.Adoption.class,
    ServiceSpec.Adoption.State.class,
    CommitInfo.UpgradeInfo.class,
    net.slavus.spaas.repo.CommitSource.class,
    net.slavus.spaas.api.HistoryResource.RunningJob.class,
    net.slavus.spaas.api.dto.NodeSummary.class,
    net.slavus.spaas.api.dto.NodeSummary.Updates.class,
    net.slavus.spaas.adopt.ComposeProjectInfo.class,
    net.slavus.spaas.adopt.ContainerInfo.class,
    net.slavus.spaas.adopt.ProxyInfo.class,
    net.slavus.spaas.adopt.Risk.class,
    net.slavus.spaas.backup.BackupStatusService.Summary.class,
    net.slavus.spaas.backup.BackupStatusService.Issue.class,
    net.slavus.spaas.backup.BackupStatusService.BackupState.class,
    net.slavus.spaas.backup.BackupStatusService.LastBackup.class,
    net.slavus.spaas.backup.BackupStatusService.Snapshot.class,
    net.slavus.spaas.backup.ControllerBackupService.Status.class,
    net.slavus.spaas.backup.BackupStep.class,
    net.slavus.spaas.backup.DeletedServicePurge.View.class,
    net.slavus.spaas.caddy.ExternalCaddyService.Blocker.class,
    net.slavus.spaas.caddy.ExternalCaddyService.Condition.class,
    net.slavus.spaas.caddy.ManualCaddyService.BlockView.class,
    net.slavus.spaas.caddy.ManualCaddyService.Conversion.class,
    net.slavus.spaas.deploy.ContainerStatusCache.Running.class,
    net.slavus.spaas.deploy.ServiceActions.ContainerState.class,
    net.slavus.spaas.jobs.Job.StepView.class,
    net.slavus.spaas.provision.NodeSecurity.Check.class,
    net.slavus.spaas.provision.NodeSecurity.Jail.class,
    net.slavus.spaas.provision.ProfileDriftService.Item.class,
    net.slavus.spaas.provision.ProfileService.ProfileInfo.class,
    net.slavus.spaas.sync.WebhookService.Delivery.class,
    Drift.class,
    net.slavus.spaas.api.DriftResource.AcceptRequest.class,
    net.slavus.spaas.api.dto.ServiceDetail.DriftInfo.class,
    net.slavus.spaas.api.dto.ServiceDetail.LastUpgrade.class,
    net.slavus.spaas.change.Attention.class,
    // jedan popis pažnje (GET /api/attention) i stavke pažnje noda (s ref-om za mount ili domenu)
    net.slavus.spaas.attention.AttentionItem.class,
    net.slavus.spaas.provision.NodeAttention.Issue.class,
    net.slavus.spaas.provision.NodeAttention.HandshakeView.class,
    // metrike (plan 8): odgovori /api/metrics/* s ugniježđenim tipovima, točke i zadnja očitanja, stanje čitanja
    net.slavus.spaas.api.dto.OverviewMetrics.class,
    net.slavus.spaas.api.dto.OverviewMetrics.NodeLoad.class,
    net.slavus.spaas.api.dto.TrafficView.class,
    net.slavus.spaas.api.dto.TrafficView.RouteRow.class,
    net.slavus.spaas.api.dto.NodeMetricsView.class,
    net.slavus.spaas.api.dto.NodeMetricsView.ServiceOnNode.class,
    net.slavus.spaas.api.dto.NodeMetricsView.All.class,
    net.slavus.spaas.api.dto.ServiceMetricsView.class,
    net.slavus.spaas.api.dto.ServiceMetricsView.ContainerNow.class,
    net.slavus.spaas.metrics.Points.class,
    net.slavus.spaas.metrics.Range.class,
    net.slavus.spaas.metrics.NodePoint.class,
    net.slavus.spaas.metrics.CtrPoint.class,
    net.slavus.spaas.metrics.HostPoint.class,
    net.slavus.spaas.metrics.Sample.Fs.class,
    net.slavus.spaas.metrics.MetricsCollector.NodeHealth.class,
    net.slavus.spaas.metrics.MetricsCollector.ReadResult.class,
    // agent način (Task 7, plan 9): odgovor PUT /api/nodes/{n}/mode i događaji docker events (Jackson JsonNode)
    net.slavus.spaas.adopt.NodeModeService.Result.class,
    net.slavus.spaas.adopt.NodeModeService.Warning.class,
    net.slavus.spaas.api.NodeResource.ModeRequest.class,
    net.slavus.spaas.agent.DockerEvent.class,
    net.slavus.spaas.metrics.LatestMetrics.NodeNow.class,
    net.slavus.spaas.metrics.LatestMetrics.CtrNow.class,
    net.slavus.spaas.metrics.LatestMetrics.HostNow.class,
    // cluster/monitoring.yml (Jackson kroz MonitoringYaml; DTO-i datoteke imaju vlastiti @RegisterForReflection)
    net.slavus.spaas.metrics.MonitoringConfig.class,
    net.slavus.spaas.metrics.MonitoringConfig.Notify.class,
    net.slavus.spaas.metrics.MonitoringConfig.Email.class,
    net.slavus.spaas.metrics.MonitoringConfig.Webhook.class,
    net.slavus.spaas.metrics.Thresholds.class,
    // obavijesti: /api/monitoring (postavke, probna poruka, zapis slanja) i tijela webhooka (vlastiti ObjectMapper)
    net.slavus.spaas.api.MonitoringResource.View.class,
    net.slavus.spaas.api.MonitoringResource.SecretsView.class,
    net.slavus.spaas.api.MonitoringResource.PutRequest.class,
    net.slavus.spaas.metrics.MonitoringYaml.NodeOverride.class,
    net.slavus.spaas.api.MonitoringResource.TestRequest.class,
    net.slavus.spaas.notify.Notifier.TestResult.class,
    net.slavus.spaas.notify.NotifyState.LogRow.class,
    net.slavus.spaas.notify.WebhookChannel.GenericBody.class,
    net.slavus.spaas.notify.WebhookChannel.GenericItem.class,
    net.slavus.spaas.notify.WebhookChannel.TextBody.class,
    // praćenje logova uživo: događaji SSE toka (JSON)
    net.slavus.spaas.logs.LogEvent.class,
    Violation.class,
    ContainerInfo.class,
    ImportRequest.class,
    ImportResponse.class,
    SaveRequest.class,
    SaveResponse.class,
    ServiceDetail.class,
    ServiceSummary.class,
    // kartica Postavke: tijelo PUT /services/{n}/settings s ugniježđenim limitima
    ServiceSettings.Request.class,
    ServiceSettings.Limit.class,
    net.slavus.spaas.change.ServiceCreation.Request.class,
    net.slavus.spaas.change.ServiceCreation.Preview.class,
    net.slavus.spaas.change.ServiceCreation.EnvKey.class,
    net.slavus.spaas.change.ServiceCreation.Warning.class,
    net.slavus.spaas.change.ServiceCreation.Step.class,
    net.slavus.spaas.change.ServiceCreation.Created.class,
    net.slavus.spaas.dns.DnsCheck.Result.class,
    AuthResource.LoginRequest.class,
    // jezik korisnika i javni podaci stranice prijave
    AuthResource.LangRequest.class,
    net.slavus.spaas.api.PublicResource.PublicInfo.class,
    // ojačavanje preuzetog servera: revizija vatrozida je JSON u SQLiteu, a ugniježđena je i u odgovoru
    FirewallAudit.Port.class,
    FirewallAudit.Result.class,
    NodeHardening.StepRequest.class,
    NodeHardening.StepView.class,
    NodeHardening.HardeningView.class,
    // ažuriranja OS-a: stanje je JSON u SQLiteu i u odgovoru; prozor je u nodes/<n>.yml
    NodeConfig.Updates.class,
    NodeConfig.AcceptedItem.class,
    net.slavus.spaas.upgrade.KeptDirs.Dismissed.class,
    OsUpdateStatus.class,
    OsUpdateStatus.PackageUpdate.class,
    OsUpdateStatusService.View.class,
    OsUpdateStatusService.PlannedReboot.class,
    NodeUpdateJob.UpdateRequest.class,
    NodeUpdateJob.RollingRequest.class,
    RebootPolicy.class,
    // MINA SSHD (SecurityUtils) poziva getInstance(...) ovih JCA klasa refleksijom
    java.security.AlgorithmParameters.class,
    java.security.KeyFactory.class,
    java.security.KeyPairGenerator.class,
    java.security.MessageDigest.class,
    java.security.Signature.class,
    java.security.cert.CertificateFactory.class,
    javax.crypto.Cipher.class,
    javax.crypto.KeyAgreement.class,
    javax.crypto.Mac.class
}, classNames = {
    // napredak plana restarta u prozoru (JSON u SQLiteu), paketno privatan
    "net.slavus.spaas.osupdate.RebootPlans$Progress",
    // oblik template.yml, privatan zapis u Template
    "net.slavus.spaas.templates.Template$Doc",
    // unos index.yml kataloga, privatan zapis u CatalogIndex
    "net.slavus.spaas.templates.CatalogIndex$EntryDoc",
    // net.i2p EdDSA JCA provider (MINA SSHD ga registrira za Ed25519); JCA instancira servise refleksijom
    "net.i2p.crypto.eddsa.EdDSASecurityProvider",
    "net.i2p.crypto.eddsa.KeyFactory",
    "net.i2p.crypto.eddsa.KeyPairGenerator",
    "net.i2p.crypto.eddsa.EdDSAEngine",
    // MINA SSHD instancira registrare providera i I/O tvornicu po imenu klase
    "org.apache.sshd.common.util.security.SunJCESecurityProviderRegistrar",
    "org.apache.sshd.common.util.security.eddsa.EdDSASecurityProviderRegistrar",
    "org.apache.sshd.common.util.security.bouncycastle.BouncyCastleSecurityProviderRegistrar",
    "org.apache.sshd.common.io.nio2.Nio2ServiceFactoryFactory",
    // JGit poruke (TranslationBundle): instance po imenu; bundleovi su u META-INF/native-image/.../resource-config.json
    "org.eclipse.jgit.internal.JGitText",
    "org.eclipse.jgit.internal.transport.sshd.SshdText"
})
public final class NativeReflection {

    private NativeReflection() {}
}
