using Maxiems.Deployer.Core.Contracts;

namespace Maxiems.Deployer.Infrastructure.Deployment;

internal static class DeploymentTaskPlans
{
    internal static string For(DeploymentPhase phase) => "Tasks: " + (phase switch
    {
        DeploymentPhase.ValidateInput => "validate payload, deployment options and component manifest",
        DeploymentPhase.ConnectBootstrap => "connect bootstrap SSH and verify pinned host identity",
        DeploymentPhase.Preflight => "inspect target OS, architecture, disk, services and existing configuration",
        DeploymentPhase.ProvisionIdentity => "verify public key; install restricted identity and verified helper assets",
        DeploymentPhase.ReconnectRestricted => "reconnect using restricted identity; verify exact sudo permissions",
        DeploymentPhase.InstallPrerequisites => "backend offline cache/packages/services; optional Sway; optional Chromium",
        DeploymentPhase.StageRelease => "begin transaction; preserve existing service state; upload and verify release",
        DeploymentPhase.VerifyRemotePayload => "confirm staged or existing payload verification",
        DeploymentPhase.ActivateRelease => "activate verified release and configure managed runtime",
        DeploymentPhase.StartServices => "migrate database; bootstrap fresh BMS; start Edge and nginx",
        DeploymentPhase.ConfigureTailscale => "configure requested Tailscale connection or keep existing setup",
        DeploymentPhase.ReconcileComponents => "read component configuration; reconcile managed properties; verify readback",
        DeploymentPhase.HealthCheck => "check services/listeners; BMS schema and API readiness; commit verified release",
        DeploymentPhase.Rollback => "restore previous release, configuration and service state",
        _ => "complete deployment checks",
    });
}
