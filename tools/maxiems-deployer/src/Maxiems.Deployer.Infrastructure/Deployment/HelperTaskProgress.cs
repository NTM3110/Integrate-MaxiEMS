using Maxiems.Deployer.Core.Contracts;
using Maxiems.Deployer.Infrastructure.Ssh;

namespace Maxiems.Deployer.Infrastructure.Deployment;

internal sealed record HelperTaskProgress(string Id, DeploymentPhaseOutcome Outcome, string Message);

// Codes and labels are local constants: no APT output, credentials or remote free text enter progress.
internal sealed class HelperProgressProtocol(string operation, Action<HelperTaskProgress> report)
{
    private static readonly Dictionary<string, (string Id, string Label)[]> Plans = new(StringComparer.Ordinal)
    {
        ["install-prerequisites"] = [("offline-cache", "Prepare verified offline APT cache"),
            ("backend-packages", "Install Java 21, nginx, PostgreSQL and network tools"),
            ("backend-verify", "Verify backend prerequisite binaries"),
            ("backend-services", "Enable PostgreSQL and NetworkManager")],
        ["install-sway"] = [("sway-check", "Check existing Sway runtime"),
            ("offline-cache", "Prepare verified offline APT cache"),
            ("sway-packages", "Install Sway, swaybg and runtime dependencies"),
            ("sway-verify", "Verify Sway runtime")],
        ["install-chromium"] = [("chromium-check", "Check existing Chromium runtime"),
            ("chromium-apt-update", "Update target APT repositories for Chromium"),
            ("chromium-packages", "Install snapd and Chromium runtime dependencies"),
            ("snap-ready", "Start snapd and wait for seed readiness"),
            ("chromium-install", "Download and install Chromium stable from Snap Store"),
            ("chromium-verify", "Verify Chromium runtime")],
    };
    private readonly Dictionary<string, DeploymentPhaseOutcome> states = new(StringComparer.Ordinal);
    private string? active;

    internal static bool Supports(string operation) => Plans.ContainsKey(operation);

    internal void Receive(string line)
    {
        if (line.Length > BoundedRemoteOutput.LineLimit)
        {
            return;
        }
        var parts = line.Split('|');
        if (parts.Length != 3 || parts[0] != "MAXIEMS_PROGRESS_V1" || !Plans.TryGetValue(operation, out var plan))
        {
            return;
        }
        var index = Array.FindIndex(plan, task => task.Id == parts[1]);
        if (index < 0 || !Enum.TryParse<DeploymentPhaseOutcome>(parts[2], out var outcome)
            || (outcome is not DeploymentPhaseOutcome.Running and not DeploymentPhaseOutcome.Passed
                and not DeploymentPhaseOutcome.Skipped and not DeploymentPhaseOutcome.Failed)
            || parts[2] != outcome.ToString())
        {
            return;
        }
        this.states.TryGetValue(parts[1], out var previous);
        if (this.states.ContainsKey(parts[1]) && (previous != DeploymentPhaseOutcome.Running || outcome == previous))
        {
            return;
        }
        if (!this.states.ContainsKey(parts[1]) && outcome is not DeploymentPhaseOutcome.Running and not DeploymentPhaseOutcome.Skipped)
        {
            return;
        }
        this.states[parts[1]] = outcome;
        this.active = outcome == DeploymentPhaseOutcome.Running ? parts[1] : null;
        report(new(parts[1], outcome, $"{operation} [{index + 1}/{plan.Length}] {plan[index].Label}: {outcome}"));
    }

    internal void Failed()
    {
        if (this.active is not null)
        {
            this.Receive($"{BoundedRemoteOutput.Prefix}{this.active}|Failed");
        }
    }
}
