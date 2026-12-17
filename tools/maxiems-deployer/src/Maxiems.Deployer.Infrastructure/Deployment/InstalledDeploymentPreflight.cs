using System.Text.Json;
using Maxiems.Deployer.Core.Transport;

namespace Maxiems.Deployer.Infrastructure.Deployment;

internal static class InstalledDeploymentPreflight
{
    internal static InvalidOperationException ProbeFailure(RemoteCommandResult result)
    {
        var detail = new string(result.StandardError.Where(character => !char.IsControl(character)).Take(512).ToArray());
        return new InvalidOperationException($"Cannot inspect the installed deployment (probe exit {result.ExitCode}). "
            + (detail.Length == 0 ? "No stderr detail was returned." : detail));
    }

    internal static async Task VerifyAsync(
        string stateJson,
        DeploymentTargetProfile targetProfile,
        DeploymentProfileMigration migration,
        Func<CancellationToken, Task> authenticate,
        CancellationToken cancellationToken,
        bool resetAdministrator = false)
    {
        using var document = JsonDocument.Parse(stateJson);
        var state = document.RootElement;
        var configured = state.GetProperty("configurationExists").GetBoolean();
        if (!configured && state.TryGetProperty("legacyConfigurationExists", out var legacy) && legacy.GetBoolean())
        {
            throw new InvalidOperationException("Legacy MAXiEMS layout detected at /etc/maxiems/config. This release cannot safely adopt its configuration/database as a fresh installation. A supported legacy migration is required; deployment has not started.");
        }
        var marker = state.GetProperty("profile");
        var profile = marker.ValueKind == JsonValueKind.Null ? null : marker.GetString();
        var bridges = state.GetProperty("managedBridgesExist").GetBoolean();
        if (profile is not null and not "demo" and not "real")
        {
            throw new InvalidOperationException("Installed deployment profile is invalid; no changes were made.");
        }
        if (profile is null && bridges)
        {
            throw new InvalidOperationException("Installed bridges have no deployment profile marker. Resolve the legacy profile before deployment; no changes were made.");
        }
        switch (migration)
        {
            case DeploymentProfileMigration.DemoToReal when targetProfile != DeploymentTargetProfile.Real || profile is null:
                throw new InvalidOperationException("demo-to-real migration requires an installed demo/real profile and target real; no changes were made.");
            case DeploymentProfileMigration.RealToDemo when targetProfile != DeploymentTargetProfile.Demo || profile is null:
                throw new InvalidOperationException("real-to-demo migration requires an installed real/demo profile and target demo; no changes were made.");
            case DeploymentProfileMigration.None when profile is not null
                && !profile.Equals(targetProfile.ToString(), StringComparison.OrdinalIgnoreCase):
                var options = targetProfile == DeploymentTargetProfile.Real
                    ? "--deploy-option real --migrate-profile demo-to-real"
                    : "--deploy-option demo --migrate-profile real-to-demo";
                throw new InvalidOperationException($"Deployment profile differs from the installed profile. Use {options}. No changes were made.");
        }
        if (configured && !resetAdministrator)
        {
            // Authenticate the running installation before identity provisioning, uploads or service changes.
            await authenticate(cancellationToken).ConfigureAwait(false);
        }
    }
}
