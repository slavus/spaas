package net.slavus.spaas.rbac;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * Pravila metoda resursa za {@link AuthorizationFilter}, bez refleksije u vrijeme izvođenja (native image).
 * GENERIRANO iz anotacija {@link Requires}, {@link AnyUser} i {@link Public}: {@code EndpointCoverageTest} puca
 * kad se razlikuje i zapisuje novi sadržaj u {@code target/EndpointPolicies.java}. Ne uređivati ručno.
 */
public final class EndpointPolicies {

    private static final Map<String, Policy> POLICIES = new HashMap<>();

    static {
        put("net.slavus.spaas.api.AccessResource#grant(java.lang.String,net.slavus.spaas.api.AccessResource$GrantRequest,io.vertx.core.http.HttpServerRequest)",
                Policy.requires(Requires.Target.SERVICE, "name", Perm.SVC_ACCESS));
        put("net.slavus.spaas.api.AccessResource#list(java.lang.String)",
                Policy.requires(Requires.Target.SERVICE, "name", Perm.SVC_VIEW));
        put("net.slavus.spaas.api.AccessResource#options(java.lang.String)",
                Policy.requires(Requires.Target.SERVICE, "name", Perm.SVC_ACCESS));
        put("net.slavus.spaas.api.AccessResource#revoke(java.lang.String,net.slavus.spaas.api.AccessResource$GrantRequest,io.vertx.core.http.HttpServerRequest)",
                Policy.requires(Requires.Target.SERVICE, "name", Perm.SVC_ACCESS));
        put("net.slavus.spaas.api.AdoptResource#caddyAbort(net.slavus.spaas.api.AdoptResource$NodeRequest,jakarta.ws.rs.container.ContainerRequestContext)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.NODE_MANAGE));
        put("net.slavus.spaas.api.AdoptResource#caddyPlan(net.slavus.spaas.api.AdoptResource$NodeRequest)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.NODE_MANAGE));
        put("net.slavus.spaas.api.AdoptResource#caddyTakeover(net.slavus.spaas.api.AdoptResource$NodeRequest,jakarta.ws.rs.container.ContainerRequestContext)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.NODE_MANAGE));
        put("net.slavus.spaas.api.AdoptResource#convert(net.slavus.spaas.api.AdoptResource$ConvertRequest,jakarta.ws.rs.container.ContainerRequestContext)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.NODE_MANAGE));
        put("net.slavus.spaas.api.AdoptResource#convertAbort(net.slavus.spaas.api.AdoptResource$ConvertRequest,jakarta.ws.rs.container.ContainerRequestContext)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.NODE_MANAGE));
        put("net.slavus.spaas.api.AdoptResource#convertPlan(net.slavus.spaas.api.AdoptResource$ConvertRequest)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.NODE_MANAGE));
        put("net.slavus.spaas.api.AdoptResource#hardening(java.lang.String)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.NODE_MANAGE));
        put("net.slavus.spaas.api.AdoptResource#hardeningRevert(java.lang.String,java.lang.String,net.slavus.spaas.adopt.NodeHardening$StepRequest,jakarta.ws.rs.container.ContainerRequestContext)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.NODE_MANAGE));
        put("net.slavus.spaas.api.AdoptResource#hardeningSkip(java.lang.String,java.lang.String,net.slavus.spaas.adopt.NodeHardening$StepRequest,jakarta.ws.rs.container.ContainerRequestContext)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.NODE_MANAGE));
        put("net.slavus.spaas.api.AdoptResource#hardeningStep(java.lang.String,java.lang.String,net.slavus.spaas.adopt.NodeHardening$StepRequest,jakarta.ws.rs.container.ContainerRequestContext)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.NODE_MANAGE));
        put("net.slavus.spaas.api.AdoptResource#importProject(net.slavus.spaas.api.AdoptResource$ImportRequest,jakarta.ws.rs.container.ContainerRequestContext)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.NODE_MANAGE));
        put("net.slavus.spaas.api.AttentionResource#all()",
                Policy.anyUser());
        put("net.slavus.spaas.api.AttentionResource#handshakes()",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.NODE_VIEW));
        put("net.slavus.spaas.api.AttentionResource#node(java.lang.String)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.NODE_VIEW));
        put("net.slavus.spaas.api.AttentionResource#nodes()",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.NODE_VIEW));
        put("net.slavus.spaas.api.AuditResource#actions()",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.AUDIT_VIEW));
        put("net.slavus.spaas.api.AuditResource#list(java.lang.String,java.lang.String,java.lang.String,java.lang.Long,int)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.AUDIT_VIEW));
        put("net.slavus.spaas.api.AuditResource#verify(boolean)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.AUDIT_VIEW));
        put("net.slavus.spaas.api.BackupResource#adminCredentials()",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.CLUSTER_SETTINGS));
        put("net.slavus.spaas.api.BackupResource#deleteTarget(jakarta.ws.rs.container.ContainerRequestContext)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.CLUSTER_SETTINGS));
        put("net.slavus.spaas.api.BackupResource#deleted()",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.CLUSTER_SETTINGS));
        put("net.slavus.spaas.api.BackupResource#last24h()",
                Policy.anyUser());
        put("net.slavus.spaas.api.BackupResource#maintenance(java.lang.String,jakarta.ws.rs.container.ContainerRequestContext)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.CLUSTER_SETTINGS));
        put("net.slavus.spaas.api.BackupResource#nodeCredentials()",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.CLUSTER_SETTINGS));
        put("net.slavus.spaas.api.BackupResource#plan(java.lang.String)",
                Policy.requires(Requires.Target.SERVICE, "name", Perm.SVC_VIEW));
        put("net.slavus.spaas.api.BackupResource#probe(net.slavus.spaas.api.BackupResource$ProbeRequest)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.CLUSTER_SETTINGS));
        put("net.slavus.spaas.api.BackupResource#purgeDeleted(java.lang.String,net.slavus.spaas.api.BackupResource$PurgeRequest,jakarta.ws.rs.container.ContainerRequestContext)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.CLUSTER_SETTINGS));
        put("net.slavus.spaas.api.BackupResource#putAdminCredentials(net.slavus.spaas.api.BackupResource$CredentialsRequest,jakarta.ws.rs.container.ContainerRequestContext)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.CLUSTER_SETTINGS));
        put("net.slavus.spaas.api.BackupResource#putReaderCredentials(net.slavus.spaas.api.BackupResource$CredentialsRequest,jakarta.ws.rs.container.ContainerRequestContext)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.CLUSTER_SETTINGS));
        put("net.slavus.spaas.api.BackupResource#putTarget(net.slavus.spaas.repo.ClusterConfig$BackupTarget,jakarta.ws.rs.container.ContainerRequestContext)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.CLUSTER_SETTINGS));
        put("net.slavus.spaas.api.BackupResource#readerCredentials()",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.CLUSTER_SETTINGS));
        put("net.slavus.spaas.api.BackupResource#restore(java.lang.String,net.slavus.spaas.api.BackupResource$RestoreRequest,jakarta.ws.rs.container.ContainerRequestContext)",
                Policy.requires(Requires.Target.SERVICE, "name", Perm.SVC_RESTORE));
        put("net.slavus.spaas.api.BackupResource#restorePlan(java.lang.String,net.slavus.spaas.api.BackupResource$RestoreRequest)",
                Policy.requires(Requires.Target.SERVICE, "name", Perm.SVC_RESTORE));
        put("net.slavus.spaas.api.BackupResource#run(java.lang.String,jakarta.ws.rs.container.ContainerRequestContext)",
                Policy.requires(Requires.Target.SERVICE, "name", Perm.SVC_BACKUP));
        put("net.slavus.spaas.api.BackupResource#snapshots(java.lang.String)",
                Policy.requires(Requires.Target.SERVICE, "name", Perm.SVC_VIEW));
        put("net.slavus.spaas.api.BackupResource#summaries()",
                Policy.anyUser());
        put("net.slavus.spaas.api.BackupResource#target()",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.CLUSTER_SETTINGS));
        put("net.slavus.spaas.api.BackupResource#verify(java.lang.String,jakarta.ws.rs.container.ContainerRequestContext)",
                Policy.requires(Requires.Target.SERVICE, "name", Perm.SVC_BACKUP));
        put("net.slavus.spaas.api.CaddyResource#checkExternal(net.slavus.spaas.api.CaddyResource$ContainerRequest)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.CLUSTER_SETTINGS));
        put("net.slavus.spaas.api.CaddyResource#conf(java.lang.String)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.CLUSTER_SETTINGS));
        put("net.slavus.spaas.api.CaddyResource#convert(int,net.slavus.spaas.caddy.ManualCaddyService$ConvertRequest,jakarta.ws.rs.container.ContainerRequestContext)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.CLUSTER_SETTINGS));
        put("net.slavus.spaas.api.CaddyResource#disableExternal(jakarta.ws.rs.container.ContainerRequestContext)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.CLUSTER_SETTINGS));
        put("net.slavus.spaas.api.CaddyResource#enableExternal(net.slavus.spaas.api.CaddyResource$ContainerRequest,jakarta.ws.rs.container.ContainerRequestContext)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.CLUSTER_SETTINGS));
        put("net.slavus.spaas.api.CaddyResource#external()",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.CLUSTER_SETTINGS));
        put("net.slavus.spaas.api.CaddyResource#saveBlock(int,net.slavus.spaas.api.CaddyResource$BlockRequest,jakarta.ws.rs.container.ContainerRequestContext)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.CLUSTER_SETTINGS));
        put("net.slavus.spaas.api.CaddyResource#saveConf(net.slavus.spaas.api.CaddyResource$ConfRequest,jakarta.ws.rs.container.ContainerRequestContext)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.CLUSTER_SETTINGS));
        put("net.slavus.spaas.api.CaddyResource#saveManual(net.slavus.spaas.api.CaddyResource$TextRequest,jakarta.ws.rs.container.ContainerRequestContext)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.CLUSTER_SETTINGS));
        put("net.slavus.spaas.api.CaddyResource#view()",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.CLUSTER_SETTINGS));
        put("net.slavus.spaas.api.ClusterResource#delete(java.lang.String,jakarta.ws.rs.container.ContainerRequestContext)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.CLUSTER_SETTINGS));
        put("net.slavus.spaas.api.ClusterResource#get(java.lang.String)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.NODE_VIEW));
        put("net.slavus.spaas.api.ClusterResource#list()",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.NODE_VIEW));
        put("net.slavus.spaas.api.ClusterResource#put(java.lang.String,net.slavus.spaas.api.ClusterResource$KeyRequest,jakarta.ws.rs.container.ContainerRequestContext)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.CLUSTER_SETTINGS));
        put("net.slavus.spaas.api.ClusterSettingsResource#changeRemote(net.slavus.spaas.change.ClusterSettingsService$RemoteRequest,jakarta.ws.rs.container.ContainerRequestContext)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.CLUSTER_SETTINGS));
        put("net.slavus.spaas.api.ClusterSettingsResource#get()",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.CLUSTER_SETTINGS));
        put("net.slavus.spaas.api.ClusterSettingsResource#probe(net.slavus.spaas.api.ClusterSettingsResource$ProbeRequest)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.CLUSTER_SETTINGS));
        put("net.slavus.spaas.api.ClusterSettingsResource#put(net.slavus.spaas.change.ClusterSettingsService$SettingsRequest,jakarta.ws.rs.container.ContainerRequestContext)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.CLUSTER_SETTINGS));
        put("net.slavus.spaas.api.ClusterSettingsResource#putDns(net.slavus.spaas.change.ClusterSettingsService$DnsRequest,jakarta.ws.rs.container.ContainerRequestContext)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.CLUSTER_SETTINGS));
        put("net.slavus.spaas.api.ControllerBackupResource#run(jakarta.ws.rs.container.ContainerRequestContext)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.CLUSTER_SETTINGS));
        put("net.slavus.spaas.api.ControllerBackupResource#status()",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.CLUSTER_SETTINGS));
        put("net.slavus.spaas.api.DnsResource#check(java.lang.String)",
                Policy.requires(Requires.Target.ANY_SERVICE, "name", Perm.SVC_CREATE, Perm.SVC_DEPLOY));
        put("net.slavus.spaas.api.DriftResource#accept(java.lang.String,boolean,jakarta.ws.rs.container.ContainerRequestContext)",
                Policy.requires(Requires.Target.SERVICE, "service", Perm.SVC_DEPLOY));
        put("net.slavus.spaas.api.DriftResource#accept(java.lang.String,java.lang.String,boolean,net.slavus.spaas.api.DriftResource$AcceptRequest,jakarta.ws.rs.container.ContainerRequestContext)",
                Policy.requires(Requires.Target.ANY_SERVICE, "name", Perm.CLUSTER_SETTINGS, Perm.SVC_DEPLOY));
        put("net.slavus.spaas.api.DriftResource#list()",
                Policy.anyUser());
        put("net.slavus.spaas.api.DriftResource#overwrite(java.lang.String,jakarta.ws.rs.container.ContainerRequestContext)",
                Policy.requires(Requires.Target.SERVICE, "service", Perm.SVC_DEPLOY));
        put("net.slavus.spaas.api.DriftResource#overwrite(java.lang.String,java.lang.String,jakarta.ws.rs.container.ContainerRequestContext)",
                Policy.requires(Requires.Target.ANY_SERVICE, "name", Perm.CLUSTER_SETTINGS, Perm.SVC_DEPLOY));
        put("net.slavus.spaas.api.HistoryResource#diff(java.lang.String)",
                Policy.anyUser());
        put("net.slavus.spaas.api.HistoryResource#list(int,java.lang.String,java.lang.String)",
                Policy.anyUser());
        put("net.slavus.spaas.api.HistoryResource#rollback(java.lang.String,net.slavus.spaas.api.HistoryResource$RollbackRequest,jakarta.ws.rs.container.ContainerRequestContext)",
                Policy.requires(Requires.Target.ANY_SERVICE, "name", Perm.SVC_RESTORE));
        put("net.slavus.spaas.api.HistoryResource#rollbackPlan(java.lang.String)",
                Policy.requires(Requires.Target.ANY_SERVICE, "name", Perm.SVC_RESTORE));
        put("net.slavus.spaas.api.ImportResource#preview(net.slavus.spaas.api.dto.ImportRequest)",
                Policy.requires(Requires.Target.ANY_SERVICE, "name", Perm.SVC_CREATE, Perm.SVC_DEPLOY));
        put("net.slavus.spaas.api.JobResource#get(java.lang.String)",
                Policy.anyUser());
        put("net.slavus.spaas.api.LdapResource#get()",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.USERS_MANAGE));
        put("net.slavus.spaas.api.LdapResource#save(net.slavus.spaas.api.LdapResource$SaveRequest,io.vertx.core.http.HttpServerRequest)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.USERS_MANAGE));
        put("net.slavus.spaas.api.LdapResource#syncNow(net.slavus.spaas.api.LdapResource$SyncRequest)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.USERS_MANAGE));
        put("net.slavus.spaas.api.LdapResource#test(net.slavus.spaas.api.LdapResource$TestRequest,io.vertx.core.http.HttpServerRequest)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.USERS_MANAGE));
        put("net.slavus.spaas.api.LdapResource#testUser(net.slavus.spaas.api.LdapResource$TestUserRequest,io.vertx.core.http.HttpServerRequest)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.USERS_MANAGE));
        put("net.slavus.spaas.api.MetricsResource#node(java.lang.String,java.lang.String)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.NODE_VIEW));
        put("net.slavus.spaas.api.MetricsResource#nodes()",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.NODE_VIEW));
        put("net.slavus.spaas.api.MetricsResource#overview()",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.NODE_VIEW));
        put("net.slavus.spaas.api.MetricsResource#service(java.lang.String,java.lang.String)",
                Policy.requires(Requires.Target.SERVICE, "name", Perm.SVC_VIEW));
        put("net.slavus.spaas.api.MetricsResource#traffic(java.lang.String)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.NODE_VIEW));
        put("net.slavus.spaas.api.MonitoringResource#get()",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.CLUSTER_SETTINGS));
        put("net.slavus.spaas.api.MonitoringResource#log()",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.CLUSTER_SETTINGS));
        put("net.slavus.spaas.api.MonitoringResource#put(net.slavus.spaas.api.MonitoringResource$PutRequest,io.vertx.core.http.HttpServerRequest)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.CLUSTER_SETTINGS));
        put("net.slavus.spaas.api.MonitoringResource#test(net.slavus.spaas.api.MonitoringResource$TestRequest,io.vertx.core.http.HttpServerRequest)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.CLUSTER_SETTINGS));
        put("net.slavus.spaas.api.NetworkResource#preflight(java.lang.String)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.CLUSTER_SETTINGS));
        put("net.slavus.spaas.api.NetworkResource#resume(net.slavus.spaas.net.NetworkSwitchService$ResumeRequest,jakarta.ws.rs.container.ContainerRequestContext)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.CLUSTER_SETTINGS));
        put("net.slavus.spaas.api.NetworkResource#start(net.slavus.spaas.net.NetworkSwitchService$SwitchRequest,jakarta.ws.rs.container.ContainerRequestContext)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.CLUSTER_SETTINGS));
        put("net.slavus.spaas.api.NetworkResource#status()",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.CLUSTER_SETTINGS));
        put("net.slavus.spaas.api.NodeResource#add(net.slavus.spaas.api.dto.AddNodeRequest,jakarta.ws.rs.container.ContainerRequestContext)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.NODE_MANAGE));
        put("net.slavus.spaas.api.NodeResource#discovery(java.lang.String)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.NODE_VIEW));
        put("net.slavus.spaas.api.NodeResource#fail2ban(java.lang.String)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.NODE_VIEW));
        put("net.slavus.spaas.api.NodeResource#fail2banConfig(java.lang.String)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.NODE_VIEW));
        put("net.slavus.spaas.api.NodeResource#install(java.lang.String,jakarta.ws.rs.container.ContainerRequestContext)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.NODE_MANAGE));
        put("net.slavus.spaas.api.NodeResource#installAll(jakarta.ws.rs.container.ContainerRequestContext)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.NODE_MANAGE));
        put("net.slavus.spaas.api.NodeResource#list()",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.NODE_VIEW));
        put("net.slavus.spaas.api.NodeResource#nodeCredentials(java.lang.String)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.CLUSTER_SETTINGS));
        put("net.slavus.spaas.api.NodeResource#osUpdates(java.lang.String)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.NODE_VIEW));
        put("net.slavus.spaas.api.NodeResource#osUpdatesCheck(java.lang.String,jakarta.ws.rs.container.ContainerRequestContext)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.NODE_MANAGE));
        put("net.slavus.spaas.api.NodeResource#preview(net.slavus.spaas.provision.ProvisionService$PreviewRequest)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.NODE_MANAGE));
        put("net.slavus.spaas.api.NodeResource#probe(net.slavus.spaas.api.dto.ProbeRequest)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.NODE_MANAGE));
        put("net.slavus.spaas.api.NodeResource#profile(java.lang.String)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.NODE_VIEW));
        put("net.slavus.spaas.api.NodeResource#profileApply(java.lang.String,jakarta.ws.rs.container.ContainerRequestContext)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.CLUSTER_SETTINGS));
        put("net.slavus.spaas.api.NodeResource#profileCheck(java.lang.String,jakarta.ws.rs.container.ContainerRequestContext)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.NODE_MANAGE));
        put("net.slavus.spaas.api.NodeResource#putNodeCredentials(java.lang.String,net.slavus.spaas.api.BackupResource$CredentialsRequest,jakarta.ws.rs.container.ContainerRequestContext)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.CLUSTER_SETTINGS));
        put("net.slavus.spaas.api.NodeResource#reboot(java.lang.String,jakarta.ws.rs.container.ContainerRequestContext)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.NODE_MANAGE));
        put("net.slavus.spaas.api.NodeResource#remove(java.lang.String,jakarta.ws.rs.container.ContainerRequestContext)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.NODE_MANAGE));
        put("net.slavus.spaas.api.NodeResource#resume(java.lang.String,jakarta.ws.rs.container.ContainerRequestContext)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.NODE_MANAGE));
        put("net.slavus.spaas.api.NodeResource#rollingUpdate(net.slavus.spaas.osupdate.NodeUpdateJob$RollingRequest,jakarta.ws.rs.container.ContainerRequestContext)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.NODE_MANAGE));
        put("net.slavus.spaas.api.NodeResource#security(java.lang.String)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.NODE_VIEW));
        put("net.slavus.spaas.api.NodeResource#setMode(java.lang.String,net.slavus.spaas.api.NodeResource$ModeRequest,jakarta.ws.rs.container.ContainerRequestContext)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.NODE_MANAGE));
        put("net.slavus.spaas.api.NodeResource#setProfiles(java.lang.String,net.slavus.spaas.provision.ProfileService$NodeProfiles,jakarta.ws.rs.container.ContainerRequestContext)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.CLUSTER_SETTINGS));
        put("net.slavus.spaas.api.NodeResource#setSchedulable(java.lang.String,net.slavus.spaas.api.NodeResource$SchedulableRequest,jakarta.ws.rs.container.ContainerRequestContext)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.NODE_MANAGE));
        put("net.slavus.spaas.api.NodeResource#unban(java.lang.String,net.slavus.spaas.api.NodeResource$UnbanRequest,jakarta.ws.rs.container.ContainerRequestContext)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.CLUSTER_SETTINGS));
        put("net.slavus.spaas.api.NodeResource#update(java.lang.String,net.slavus.spaas.api.NodeResource$BasePathRequest,jakarta.ws.rs.container.ContainerRequestContext)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.NODE_MANAGE));
        put("net.slavus.spaas.api.NodeResource#update(java.lang.String,net.slavus.spaas.osupdate.NodeUpdateJob$UpdateRequest,jakarta.ws.rs.container.ContainerRequestContext)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.NODE_MANAGE));
        put("net.slavus.spaas.api.ProfileResource#checkAll(jakarta.ws.rs.container.ContainerRequestContext)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.NODE_MANAGE));
        put("net.slavus.spaas.api.ProfileResource#delete(java.lang.String,jakarta.ws.rs.container.ContainerRequestContext)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.CLUSTER_SETTINGS));
        put("net.slavus.spaas.api.ProfileResource#list()",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.NODE_VIEW));
        put("net.slavus.spaas.api.ProfileResource#put(java.lang.String,java.lang.String,jakarta.ws.rs.container.ContainerRequestContext)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.CLUSTER_SETTINGS));
        put("net.slavus.spaas.api.ProfileResource#yaml(java.lang.String)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.NODE_VIEW));
        put("net.slavus.spaas.api.PublicResource#info()",
                Policy.open());
        put("net.slavus.spaas.api.RbacResource#get()",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.USERS_MANAGE));
        put("net.slavus.spaas.api.RbacResource#raw()",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.USERS_MANAGE));
        put("net.slavus.spaas.api.RbacResource#saveRaw(net.slavus.spaas.api.RbacResource$RawRequest,io.vertx.core.http.HttpServerRequest)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.USERS_MANAGE));
        put("net.slavus.spaas.api.RbacResource#saveRoles(net.slavus.spaas.api.RbacResource$RolesRequest,io.vertx.core.http.HttpServerRequest)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.USERS_MANAGE));
        put("net.slavus.spaas.api.RouteResource#deletePeer(java.lang.String,net.slavus.spaas.api.RouteResource$DeleteRequest,jakarta.ws.rs.container.ContainerRequestContext)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.CLUSTER_SETTINGS));
        put("net.slavus.spaas.api.RouteResource#deleteRoute(java.lang.String,net.slavus.spaas.api.RouteResource$DeleteRequest,jakarta.ws.rs.container.ContainerRequestContext)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.CLUSTER_SETTINGS));
        put("net.slavus.spaas.api.RouteResource#overview()",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.NODE_VIEW));
        put("net.slavus.spaas.api.RouteResource#peer(java.lang.String)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.NODE_VIEW));
        put("net.slavus.spaas.api.RouteResource#peers()",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.NODE_VIEW));
        put("net.slavus.spaas.api.RouteResource#probe(java.lang.String)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.CLUSTER_SETTINGS));
        put("net.slavus.spaas.api.RouteResource#route(java.lang.String)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.NODE_VIEW));
        put("net.slavus.spaas.api.RouteResource#savePeer(java.lang.String,net.slavus.spaas.routes.ExternalRouteService$PeerRequest,jakarta.ws.rs.container.ContainerRequestContext)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.CLUSTER_SETTINGS));
        put("net.slavus.spaas.api.RouteResource#saveRoute(java.lang.String,net.slavus.spaas.routes.ExternalRouteService$RouteRequest,jakarta.ws.rs.container.ContainerRequestContext)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.CLUSTER_SETTINGS));
        put("net.slavus.spaas.api.RouteResource#upgradeCaddy(jakarta.ws.rs.container.ContainerRequestContext)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.CLUSTER_SETTINGS));
        put("net.slavus.spaas.api.SecretsResource#addRecipient(net.slavus.spaas.api.SecretsResource$AddRecipient,jakarta.ws.rs.container.ContainerRequestContext)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.CLUSTER_SETTINGS));
        put("net.slavus.spaas.api.SecretsResource#overview()",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.CLUSTER_SETTINGS));
        put("net.slavus.spaas.api.SecretsResource#removeRecipient(java.lang.String,jakarta.ws.rs.container.ContainerRequestContext)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.CLUSTER_SETTINGS));
        put("net.slavus.spaas.api.SecretsResource#rotate(net.slavus.spaas.api.SecretsResource$RotateRequest,jakarta.ws.rs.container.ContainerRequestContext)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.CLUSTER_SETTINGS));
        put("net.slavus.spaas.api.ServiceResource#action(java.lang.String,java.lang.String,jakarta.ws.rs.container.ContainerRequestContext)",
                Policy.requires(Requires.Target.SERVICE, "name", Perm.SVC_CONTROL));
        put("net.slavus.spaas.api.ServiceResource#containerStates(java.lang.String)",
                Policy.requires(Requires.Target.SERVICE, "name", Perm.SVC_VIEW));
        put("net.slavus.spaas.api.ServiceResource#create(net.slavus.spaas.change.ServiceCreation$Request,jakarta.ws.rs.container.ContainerRequestContext)",
                Policy.requires(Requires.Target.ANY_SERVICE, "name", Perm.SVC_CREATE));
        put("net.slavus.spaas.api.ServiceResource#delete(java.lang.String,net.slavus.spaas.api.ServiceResource$DeleteRequest,jakarta.ws.rs.container.ContainerRequestContext)",
                Policy.requires(Requires.Target.SERVICE, "name", Perm.SVC_DELETE));
        put("net.slavus.spaas.api.ServiceResource#dismissMove(java.lang.String)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.NODE_MANAGE));
        put("net.slavus.spaas.api.ServiceResource#envHistory(java.lang.String)",
                Policy.requires(Requires.Target.SERVICE, "name", Perm.SVC_VIEW));
        put("net.slavus.spaas.api.ServiceResource#get(java.lang.String)",
                Policy.requires(Requires.Target.SERVICE, "name", Perm.SVC_VIEW));
        put("net.slavus.spaas.api.ServiceResource#head()",
                Policy.anyUser());
        put("net.slavus.spaas.api.ServiceResource#initialCredentials(java.lang.String,jakarta.ws.rs.container.ContainerRequestContext)",
                Policy.requires(Requires.Target.SERVICE, "name", Perm.SVC_VIEW));
        put("net.slavus.spaas.api.ServiceResource#list(java.lang.String)",
                Policy.anyUser());
        put("net.slavus.spaas.api.ServiceResource#logStream(java.lang.String,java.lang.String,int,java.lang.String,jakarta.ws.rs.container.ContainerRequestContext,io.vertx.core.http.HttpServerRequest)",
                Policy.requires(Requires.Target.SERVICE, "name", Perm.SVC_LOGS));
        put("net.slavus.spaas.api.ServiceResource#logs(java.lang.String,int)",
                Policy.requires(Requires.Target.SERVICE, "name", Perm.SVC_LOGS));
        put("net.slavus.spaas.api.ServiceResource#move(java.lang.String,net.slavus.spaas.api.ServiceResource$MoveRequest,jakarta.ws.rs.container.ContainerRequestContext)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.NODE_MANAGE));
        put("net.slavus.spaas.api.ServiceResource#moveOptions(java.lang.String)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.NODE_MANAGE));
        put("net.slavus.spaas.api.ServiceResource#preview(net.slavus.spaas.change.ServiceCreation$Request)",
                Policy.requires(Requires.Target.ANY_SERVICE, "name", Perm.SVC_CREATE));
        put("net.slavus.spaas.api.ServiceResource#release(java.lang.String,jakarta.ws.rs.container.ContainerRequestContext)",
                Policy.requires(Requires.Target.SERVICE, "name", Perm.SVC_DELETE));
        put("net.slavus.spaas.api.ServiceResource#rerunPostInstall(java.lang.String,jakarta.ws.rs.container.ContainerRequestContext)",
                Policy.requires(Requires.Target.SERVICE, "name", Perm.SVC_DEPLOY));
        put("net.slavus.spaas.api.ServiceResource#resolveMove(java.lang.String,net.slavus.spaas.api.ServiceResource$DeleteRequest,jakarta.ws.rs.container.ContainerRequestContext)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.NODE_MANAGE));
        put("net.slavus.spaas.api.ServiceResource#revealEnv(java.lang.String,net.slavus.spaas.api.ServiceResource$RevealRequest,io.vertx.core.http.HttpServerRequest)",
                Policy.requires(Requires.Target.SERVICE, "name", Perm.SVC_SECRETS));
        put("net.slavus.spaas.api.ServiceResource#save(java.lang.String,net.slavus.spaas.api.dto.SaveRequest,jakarta.ws.rs.container.ContainerRequestContext)",
                Policy.requires(Requires.Target.SERVICE, "name", Perm.SVC_DEPLOY, Perm.SVC_ENV));
        put("net.slavus.spaas.api.ServiceResource#saveSettings(java.lang.String,net.slavus.spaas.change.ServiceSettings$Request,jakarta.ws.rs.container.ContainerRequestContext)",
                Policy.requires(Requires.Target.SERVICE, "name", Perm.SVC_DEPLOY));
        put("net.slavus.spaas.api.ServiceResource#status()",
                Policy.anyUser());
        put("net.slavus.spaas.api.ServiceTlsResource#deliver(java.lang.String,jakarta.ws.rs.container.ContainerRequestContext)",
                Policy.requires(Requires.Target.SERVICE, "name", Perm.SVC_DEPLOY));
        put("net.slavus.spaas.api.ServiceTlsResource#get(java.lang.String)",
                Policy.requires(Requires.Target.SERVICE, "name", Perm.SVC_VIEW));
        put("net.slavus.spaas.api.SystemResource#overview()",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.CLUSTER_SETTINGS));
        put("net.slavus.spaas.api.SystemResource#plan(java.lang.String)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.CLUSTER_SETTINGS));
        put("net.slavus.spaas.api.SystemResource#refresh()",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.CLUSTER_SETTINGS));
        put("net.slavus.spaas.api.SystemResource#start(net.slavus.spaas.api.SystemResource$SelfUpgradeRequest,jakarta.ws.rs.container.ContainerRequestContext)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.CLUSTER_SETTINGS));
        put("net.slavus.spaas.api.TemplateResource#catalogs()",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.CLUSTER_SETTINGS));
        put("net.slavus.spaas.api.TemplateResource#diff(java.lang.String,java.lang.String)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.CLUSTER_SETTINGS));
        put("net.slavus.spaas.api.TemplateResource#get(java.lang.String)",
                Policy.requires(Requires.Target.ANY_SERVICE, "name", Perm.SVC_CREATE));
        put("net.slavus.spaas.api.TemplateResource#list()",
                Policy.requires(Requires.Target.ANY_SERVICE, "name", Perm.SVC_CREATE));
        put("net.slavus.spaas.api.TemplateResource#putSource(java.lang.String,net.slavus.spaas.api.TemplateResource$SourceRequest,jakarta.ws.rs.container.ContainerRequestContext)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.CLUSTER_SETTINGS));
        put("net.slavus.spaas.api.TemplateResource#refresh(java.lang.String,jakarta.ws.rs.container.ContainerRequestContext)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.CLUSTER_SETTINGS));
        put("net.slavus.spaas.api.TemplateResource#refreshAll(jakarta.ws.rs.container.ContainerRequestContext)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.CLUSTER_SETTINGS));
        put("net.slavus.spaas.api.TemplateResource#removeSource(java.lang.String,jakarta.ws.rs.container.ContainerRequestContext)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.CLUSTER_SETTINGS));
        put("net.slavus.spaas.api.TemplateResource#repin(java.lang.String,net.slavus.spaas.api.TemplateResource$PinRequest,jakarta.ws.rs.container.ContainerRequestContext)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.CLUSTER_SETTINGS));
        put("net.slavus.spaas.api.TemplateResource#vendor(java.lang.String,java.lang.String,net.slavus.spaas.api.TemplateResource$VendorRequest,jakarta.ws.rs.container.ContainerRequestContext)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.CLUSTER_SETTINGS));
        put("net.slavus.spaas.api.UpgradeResource#delete(java.lang.String,jakarta.ws.rs.container.ContainerRequestContext)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.CLUSTER_SETTINGS));
        put("net.slavus.spaas.api.UpgradeResource#deleteCredentials(java.lang.String,jakarta.ws.rs.container.ContainerRequestContext)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.CLUSTER_SETTINGS));
        put("net.slavus.spaas.api.UpgradeResource#dismiss(java.lang.String)",
                Policy.requires(Requires.Target.SERVICE, "name", Perm.SVC_UPGRADE));
        put("net.slavus.spaas.api.UpgradeResource#dismissKeptDirs(java.lang.String)",
                Policy.requires(Requires.Target.SERVICE, "name", Perm.SVC_UPGRADE));
        put("net.slavus.spaas.api.UpgradeResource#list()",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.CLUSTER_SETTINGS));
        put("net.slavus.spaas.api.UpgradeResource#options(java.lang.String)",
                Policy.requires(Requires.Target.SERVICE, "name", Perm.SVC_VIEW));
        put("net.slavus.spaas.api.UpgradeResource#plan(java.lang.String,net.slavus.spaas.api.UpgradeResource$UpgradeRequest)",
                Policy.requires(Requires.Target.SERVICE, "name", Perm.SVC_UPGRADE));
        put("net.slavus.spaas.api.UpgradeResource#put(java.lang.String,net.slavus.spaas.api.UpgradeResource$RegistryRequest,jakarta.ws.rs.container.ContainerRequestContext)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.CLUSTER_SETTINGS));
        put("net.slavus.spaas.api.UpgradeResource#refresh(java.lang.String)",
                Policy.requires(Requires.Target.SERVICE, "name", Perm.SVC_UPGRADE));
        put("net.slavus.spaas.api.UpgradeResource#releasePgMajor(java.lang.String,java.lang.String)",
                Policy.requires(Requires.Target.SERVICE, "name", Perm.SVC_UPGRADE));
        put("net.slavus.spaas.api.UpgradeResource#upgrade(java.lang.String,net.slavus.spaas.api.UpgradeResource$UpgradeRequest,jakarta.ws.rs.container.ContainerRequestContext)",
                Policy.requires(Requires.Target.SERVICE, "name", Perm.SVC_UPGRADE));
        put("net.slavus.spaas.api.UserResource#assignments(java.lang.String,java.util.List,io.vertx.core.http.HttpServerRequest)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.USERS_MANAGE));
        put("net.slavus.spaas.api.UserResource#create(net.slavus.spaas.api.UserResource$CreateRequest,io.vertx.core.http.HttpServerRequest)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.USERS_MANAGE));
        put("net.slavus.spaas.api.UserResource#delete(java.lang.String,io.vertx.core.http.HttpServerRequest)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.USERS_MANAGE));
        put("net.slavus.spaas.api.UserResource#deleteSshKey(java.lang.String)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.USERS_MANAGE));
        put("net.slavus.spaas.api.UserResource#list()",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.USERS_MANAGE));
        put("net.slavus.spaas.api.UserResource#putSshKey(java.lang.String,net.slavus.spaas.auth.AuthResource$SshKeyRequest)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.USERS_MANAGE));
        put("net.slavus.spaas.api.UserResource#resetTotp(java.lang.String,io.vertx.core.http.HttpServerRequest)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.USERS_MANAGE));
        put("net.slavus.spaas.api.UserResource#sshKey(java.lang.String)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.USERS_MANAGE));
        put("net.slavus.spaas.api.UserResource#update(java.lang.String,net.slavus.spaas.api.UserResource$UpdateRequest,java.lang.String,io.vertx.core.http.HttpServerRequest)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.USERS_MANAGE));
        put("net.slavus.spaas.auth.AuthResource#breakglassReviewed(jakarta.ws.rs.container.ContainerRequestContext)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.USERS_MANAGE));
        put("net.slavus.spaas.auth.AuthResource#deleteMySshKey(jakarta.ws.rs.container.ContainerRequestContext)",
                Policy.anyUser());
        put("net.slavus.spaas.auth.AuthResource#endViewAs(java.lang.String,jakarta.ws.rs.container.ContainerRequestContext,io.vertx.core.http.HttpServerRequest)",
                Policy.anyUser());
        put("net.slavus.spaas.auth.AuthResource#enroll(net.slavus.spaas.auth.AuthResource$TotpRequest,java.lang.String,io.vertx.core.http.HttpServerRequest)",
                Policy.open());
        put("net.slavus.spaas.auth.AuthResource#login(net.slavus.spaas.auth.AuthResource$LoginRequest,java.lang.String,io.vertx.core.http.HttpServerRequest)",
                Policy.open());
        put("net.slavus.spaas.auth.AuthResource#logout(java.lang.String,jakarta.ws.rs.container.ContainerRequestContext,io.vertx.core.http.HttpServerRequest)",
                Policy.anyUser());
        put("net.slavus.spaas.auth.AuthResource#me(jakarta.ws.rs.container.ContainerRequestContext)",
                Policy.anyUser());
        put("net.slavus.spaas.auth.AuthResource#mySshKey(jakarta.ws.rs.container.ContainerRequestContext)",
                Policy.anyUser());
        put("net.slavus.spaas.auth.AuthResource#password(net.slavus.spaas.auth.AuthResource$PasswordRequest,java.lang.String,jakarta.ws.rs.container.ContainerRequestContext,io.vertx.core.http.HttpServerRequest)",
                Policy.anyUser());
        put("net.slavus.spaas.auth.AuthResource#putMySshKey(net.slavus.spaas.auth.AuthResource$SshKeyRequest,jakarta.ws.rs.container.ContainerRequestContext)",
                Policy.anyUser());
        put("net.slavus.spaas.auth.AuthResource#setLang(net.slavus.spaas.auth.AuthResource$LangRequest,jakarta.ws.rs.container.ContainerRequestContext)",
                Policy.anyUser());
        put("net.slavus.spaas.auth.AuthResource#totp(net.slavus.spaas.auth.AuthResource$TotpRequest,java.lang.String,io.vertx.core.http.HttpServerRequest)",
                Policy.open());
        put("net.slavus.spaas.auth.AuthResource#viewAs(net.slavus.spaas.auth.AuthResource$ViewAsRequest,java.lang.String,jakarta.ws.rs.container.ContainerRequestContext,io.vertx.core.http.HttpServerRequest)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.USERS_MANAGE));
        put("net.slavus.spaas.setup.SetupResource#info(jakarta.ws.rs.core.HttpHeaders,io.vertx.core.http.HttpServerRequest)",
                Policy.open());
        put("net.slavus.spaas.setup.SetupResource#probe(jakarta.ws.rs.core.HttpHeaders,io.vertx.core.http.HttpServerRequest,net.slavus.spaas.setup.SetupService$RepoProbeRequest)",
                Policy.open());
        put("net.slavus.spaas.setup.SetupResource#setup(jakarta.ws.rs.core.HttpHeaders,io.vertx.core.http.HttpServerRequest,net.slavus.spaas.setup.SetupService$SetupRequest)",
                Policy.open());
        put("net.slavus.spaas.sync.WebhookResource#disable(jakarta.ws.rs.container.ContainerRequestContext)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.CLUSTER_SETTINGS));
        put("net.slavus.spaas.sync.WebhookResource#receive(java.io.InputStream,java.lang.String,java.lang.String,java.lang.String,java.lang.String)",
                Policy.open());
        put("net.slavus.spaas.sync.WebhookResource#rotate(jakarta.ws.rs.container.ContainerRequestContext)",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.CLUSTER_SETTINGS));
        put("net.slavus.spaas.sync.WebhookResource#status()",
                Policy.requires(Requires.Target.CLUSTER, "name", Perm.CLUSTER_SETTINGS));
    }

    private EndpointPolicies() {}

    private static void put(String key, Policy policy) {
        if (POLICIES.put(key, policy) != null) {
            throw new IllegalStateException("Dvostruko pravilo za " + key);
        }
    }

    /** Pravilo metode; prazno znači da metoda nema pravila (filtar je odbija). */
    public static Optional<Policy> of(String key) {
        return Optional.ofNullable(POLICIES.get(key));
    }

    /** Ključ metode: klasa resursa, ime i tipovi parametara (razlikuje preopterećene metode). */
    public static String key(Class<?> type, String method, Class<?>[] params) {
        return type.getName() + "#" + method + "(" + (params == null ? ""
                : Arrays.stream(params).map(Class::getName).collect(Collectors.joining(","))) + ")";
    }
}
