using Maxiems.Deployer.Core.Contracts;
using Maxiems.Deployer.Core.Lifecycle;
using Maxiems.Deployer.Infrastructure.OpenEms;
using Maxiems.Deployer.Infrastructure.Payload;

namespace Maxiems.Deployer.Infrastructure.Deployment;

internal sealed record DeploymentRecoveryResult(
    DeploymentFinalState State,
    RollbackAudit? Audit);

internal static class DeploymentFailureRecovery
{
    public static async Task<DeploymentRecoveryResult> RecoverAsync(
        ReleaseId releaseId,
        string? previousRelease,
        bool transactionActive,
        SshReleaseTransactionClient? transaction,
        OpenEmsManagedCheckpoint? componentCheckpoint,
        DeploymentApiSession? api,
        DeploymentRemoteOperations? operations,
        DeploymentRunBuilder run,
        Exception? transportFailure = null,
        bool resetAdministrator = false)
    {
        return await RecoverWithActionsAsync(previousRelease, transactionActive, componentCheckpoint is not null,
            componentCheckpoint is not null && api is not null
                ? () => new OpenEmsComponentReconciler(api.Client).RestoreAsync(componentCheckpoint, CancellationToken.None) : null,
            componentCheckpoint is not null && api is not null
                ? () => new OpenEmsComponentReconciler(api.Client).VerifyAsync(componentCheckpoint, CancellationToken.None) : null,
            transaction is not null ? () => transaction.AbortAsync(releaseId, CancellationToken.None) : null,
            api is not null && operations is not null ? async releaseRestored =>
            {
                if (!transactionActive || !releaseRestored)
                {
                    await operations.RunAsync("service", ["restart"], CancellationToken.None).ConfigureAwait(false);
                }
                await new OpenEmsReadinessProbe(api.Client).WaitAsync(TimeSpan.FromMinutes(3), TimeSpan.FromSeconds(2),
                    CancellationToken.None).ConfigureAwait(false);
            } : null, run, transportFailure, resetAdministrator).ConfigureAwait(false);
    }

    // Keep transport effects explicit so recovery ordering can be verified without an SSH device.
    internal static async Task<DeploymentRecoveryResult> RecoverWithActionsAsync(
        string? previousRelease,
        bool transactionActive,
        bool hasComponentCheckpoint,
        Func<Task>? restoreComponents,
        Func<Task>? verifyComponents,
        Func<Task>? abortRelease,
        Func<bool, Task>? prepareRestoredApi,
        DeploymentRunBuilder run,
        Exception? transportFailure = null,
        bool resetAdministrator = false)
    {
        var attempted = transactionActive || hasComponentCheckpoint;
        if (!attempted)
            return new(DeploymentFinalState.Failed, null);
        var failures = new List<Exception>();
        if (transportFailure is not null)
            failures.Add(transportFailure);
        var componentsRestored = !hasComponentCheckpoint;
        if (hasComponentCheckpoint && restoreComponents is null)
        {
            failures.Add(new IOException("Recovery API transport is unavailable."));
        }
        if (hasComponentCheckpoint && restoreComponents is not null)
        {
            try
            {
                await run.RecoveryTaskAsync(DeploymentPhase.Rollback, "restore-components", "Restore managed component checkpoint",
                    restoreComponents).ConfigureAwait(false);
                if (resetAdministrator)
                {
                    // Abort restores the unknown previous password. Verify while the new one still works.
                    if (verifyComponents is null)
                        throw new IOException("Recovery API verification is unavailable.");
                    await run.RecoveryTaskAsync(DeploymentPhase.Rollback, "verify-restored-components", "Verify restored managed component state",
                    verifyComponents).ConfigureAwait(false);
                }
                componentsRestored = true;
            }
            catch (Exception exception)
            {
                failures.Add(exception);
            }
        }

        var releaseRestored = !transactionActive;
        if (transactionActive && abortRelease is null)
        {
            failures.Add(new IOException("Recovery release transport is unavailable."));
        }
        if (transactionActive && abortRelease is not null)
        {
            try
            {
                // Always attempt file/credential recovery, even if component restoration or verification failed.
                await run.RecoveryTaskAsync(DeploymentPhase.Rollback, "restore-release", "Restore previous release, configuration, credentials and service state",
                    abortRelease).ConfigureAwait(false);
                releaseRestored = true;
            }
            catch (Exception exception)
            {
                failures.Add(exception);
            }
        }

        if (!resetAdministrator && componentsRestored && hasComponentCheckpoint
            && prepareRestoredApi is not null && verifyComponents is not null)
        {
            try
            {
                await run.RecoveryTaskAsync(DeploymentPhase.Rollback, "restore-api-ready", "Await restored OpenEMS API readiness",
                    () => prepareRestoredApi(releaseRestored)).ConfigureAwait(false);
                await run.RecoveryTaskAsync(DeploymentPhase.Rollback, "verify-restored-components", "Verify restored managed component state",
                    verifyComponents).ConfigureAwait(false);
            }
            catch (Exception exception)
            {
                failures.Add(exception);
            }
        }

        var succeeded = releaseRestored && componentsRestored && failures.Count == 0;
        var summary = succeeded
            ? resetAdministrator
                ? "Release and prior credentials restored; managed component state verified before credential restoration when captured."
                : "Release and managed component state rolled back and verified."
            : "Rollback failed: " + string.Join(" | ", failures.Select(failure => failure.Message));
        run.Rollback(succeeded, summary);
        return new(succeeded ? DeploymentFinalState.RolledBack : DeploymentFinalState.Failed,
            new(true, releaseRestored && previousRelease is not null and not "absent", previousRelease, summary));
    }
}
