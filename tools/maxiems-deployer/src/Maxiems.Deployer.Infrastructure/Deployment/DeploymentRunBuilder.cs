using System.Collections.Immutable;
using Maxiems.Deployer.Core.Contracts;
using Maxiems.Deployer.Core.Lifecycle;
using Maxiems.Deployer.Core.Manufacturing;
using Maxiems.Deployer.Core.Security;

namespace Maxiems.Deployer.Infrastructure.Deployment;

internal sealed class DeploymentRunBuilder(
    ReleaseId releaseId,
    SecretRedactor redactor,
    Action<DeploymentExecutionEvent>? progress,
    TimeProvider? timeProvider = null,
    TimeSpan? heartbeatInterval = null)
{
    private readonly object progressGate = new();
    private readonly TimeSpan heartbeatInterval = heartbeatInterval ?? TimeSpan.FromSeconds(15);
    private readonly Dictionary<DeploymentPhase, string> currentTasks = [];
    private readonly TimeProvider clock = timeProvider ?? TimeProvider.System;
    private readonly Guid deploymentId = Guid.NewGuid();
    private readonly List<DeploymentPhaseResult> phases = [];
    private readonly List<RedactedLogEvent> logs = [];
    private readonly List<DeploymentCheckEvidence> checks = [];
    private readonly Dictionary<string, string> versions = new(StringComparer.Ordinal);
    private readonly DateTimeOffset startedAt = (timeProvider ?? TimeProvider.System).GetUtcNow();
    public DeploymentPhase? LastFailedPhase
    {
        get; private set;
    }

    public async Task<T> PhaseAsync<T>(DeploymentPhase phase, Func<Task<T>> action, string? message = null)
    {
        var started = this.clock.GetUtcNow();
        var plan = redactor.RedactFreeText(message ?? DeploymentTaskPlans.For(phase));
        this.logs.Add(this.Log(phase, "phase.plan", plan));
        progress?.Invoke(new(phase, DeploymentPhaseOutcome.Running, started, plan));
        using var heartbeatCancellation = new CancellationTokenSource();
        var heartbeat = this.HeartbeatAsync(phase, started, heartbeatCancellation.Token);
        try
        {
            var result = await this.TaskAsync(phase, "phase-main", "Main task: " + plan, action).ConfigureAwait(false);
            await heartbeatCancellation.CancelAsync().ConfigureAwait(false);
            await heartbeat.ConfigureAwait(false);
            var completed = this.clock.GetUtcNow();
            this.phases.Add(new(phase, DeploymentPhaseOutcome.Passed, started, completed, completed - started, null, message));
            this.logs.Add(this.Log(phase, "phase.passed", $"{phase} passed."));
            progress?.Invoke(new(phase, DeploymentPhaseOutcome.Passed, completed, message));
            return result;
        }
        catch (Exception exception)
        {
            await heartbeatCancellation.CancelAsync().ConfigureAwait(false);
            await heartbeat.ConfigureAwait(false);
            this.LastFailedPhase = phase;
            var completed = this.clock.GetUtcNow();
            var safe = redactor.RedactFreeText(exception.Message);
            this.phases.Add(new(phase, DeploymentPhaseOutcome.Failed, started, completed, completed - started,
                "phase-failed", safe));
            this.logs.Add(this.Log(phase, "phase.failed", safe, DeploymentLogLevel.Error));
            progress?.Invoke(new(phase, DeploymentPhaseOutcome.Failed, completed, safe));
            throw;
        }
    }

    public async Task PhaseAsync(DeploymentPhase phase, Func<Task> action, string? message = null) =>
        _ = await this.PhaseAsync(phase, async () =>
        {
            await action().ConfigureAwait(false);
            return true;
        }, message).ConfigureAwait(false);

    // Recovery uses the existing final Rollback record; these tasks must not create
    // a second phase result or overwrite the original failed deployment phase.
    internal async Task<T> RecoveryTaskAsync<T>(DeploymentPhase phase, string id, string label, Func<Task<T>> action)
    {
        using var cancellation = new CancellationTokenSource();
        var heartbeat = this.HeartbeatAsync(phase, this.clock.GetUtcNow(), cancellation.Token);
        try
        {
            return await this.TaskAsync(phase, id, label, action).ConfigureAwait(false);
        }
        finally
        {
            await cancellation.CancelAsync().ConfigureAwait(false);
            await heartbeat.ConfigureAwait(false);
        }
    }

    internal async Task RecoveryTaskAsync(DeploymentPhase phase, string id, string label, Func<Task> action)
    {
        await this.RecoveryTaskAsync(phase, id, label, async () =>
        {
            await action().ConfigureAwait(false);
            return true;
        }).ConfigureAwait(false);
    }

    internal async Task<T> TaskAsync<T>(DeploymentPhase phase, string id, string label, Func<Task<T>> action)
    {
        this.TaskProgress(phase, new(id, DeploymentPhaseOutcome.Running, label + ": Running"));
        try
        {
            var result = await action().ConfigureAwait(false);
            this.TaskProgress(phase, new(id, DeploymentPhaseOutcome.Passed, label + ": Passed"));
            return result;
        }
        catch
        {
            this.TaskProgress(phase, new(id, DeploymentPhaseOutcome.Failed, label + ": Failed"));
            throw;
        }
    }

    internal async Task TaskAsync(DeploymentPhase phase, string id, string label, Func<Task> action)
    {
        await this.TaskAsync(phase, id, label, async () =>
        {
            await action().ConfigureAwait(false);
            return true;
        }).ConfigureAwait(false);
    }

    internal void TaskProgress(DeploymentPhase phase, HelperTaskProgress update)
    {
        lock (this.progressGate)
        {
            var safe = redactor.RedactFreeText(update.Message);
            this.currentTasks[phase] = safe;
            this.logs.Add(this.Log(phase, "task." + update.Outcome.ToString().ToLowerInvariant(), safe));
            progress?.Invoke(new(phase, DeploymentPhaseOutcome.Running, this.clock.GetUtcNow(), safe)
            {
                TaskId = update.Id,
                TaskOutcome = update.Outcome,
            });
        }
    }

    private async Task HeartbeatAsync(DeploymentPhase phase, DateTimeOffset started, CancellationToken cancellationToken)
    {
        using var timer = new PeriodicTimer(this.heartbeatInterval, this.clock);
        try
        {
            while (await timer.WaitForNextTickAsync(cancellationToken).ConfigureAwait(false))
            {
                lock (this.progressGate)
                {
                    var now = this.clock.GetUtcNow();
                    var elapsed = now - started;
                    var task = this.currentTasks.GetValueOrDefault(phase, DeploymentTaskPlans.For(phase));
                    progress?.Invoke(new(phase, DeploymentPhaseOutcome.Running, now,
                        $"Still running; elapsed {elapsed:hh\\:mm\\:ss}. {task}") { Elapsed = elapsed });
                }
            }
        }
        catch (OperationCanceledException) when (cancellationToken.IsCancellationRequested)
        {
            // The phase owns and awaits its timer; no heartbeat survives completion.
        }
    }

    public void AddCheck(string code, bool passed, string summary) =>
        this.checks.Add(new(code, passed, redactor.RedactFreeText(summary)));

    public void AddVersion(string name, string value) => this.versions[name] = value;

    public void Warning(DeploymentPhase phase, string code, string message)
    {
        var safe = redactor.RedactFreeText(message);
        this.logs.Add(this.Log(phase, code, safe, DeploymentLogLevel.Warning));
        progress?.Invoke(new(phase, DeploymentPhaseOutcome.Running, this.clock.GetUtcNow(), "WARNING: " + safe));
    }

    public void TailscaleUri(DeploymentPhase phase, Uri uri) =>
        progress?.Invoke(new(phase, DeploymentPhaseOutcome.Running, this.clock.GetUtcNow(),
            "Complete Tailscale authentication in the browser.", uri));

    public void Rollback(bool succeeded, string summary)
    {
        var now = this.clock.GetUtcNow();
        var outcome = succeeded ? DeploymentPhaseOutcome.RolledBack : DeploymentPhaseOutcome.Failed;
        this.phases.Add(new(DeploymentPhase.Rollback, outcome, now, now, TimeSpan.Zero,
            succeeded ? null : "rollback-failed", redactor.RedactFreeText(summary)));
        progress?.Invoke(new(DeploymentPhase.Rollback, outcome, now, redactor.RedactFreeText(summary)));
    }

    public void FailureDiagnostics(string message)
    {
        var now = this.clock.GetUtcNow();
        var safe = redactor.RedactFreeText(message);
        this.logs.Add(this.Log(
            DeploymentPhase.FailureDiagnostics,
            "failure.diagnostics",
            safe,
            DeploymentLogLevel.Warning));
        progress?.Invoke(new(
            DeploymentPhase.FailureDiagnostics,
            DeploymentPhaseOutcome.Running,
            now,
            safe));
    }

    public DeploymentRunRecord Finish(
        DeploymentFinalState state,
        string payloadSha256,
        RollbackAudit? rollback = null,
        ManufacturingReportContext? manufacturing = null)
    {
        var completed = this.clock.GetUtcNow();
        if (state == DeploymentFinalState.Succeeded)
        {
            this.phases.Add(new(DeploymentPhase.Complete, DeploymentPhaseOutcome.Passed,
                completed, completed, TimeSpan.Zero, null, "Deployment completed."));
            progress?.Invoke(new(DeploymentPhase.Complete, DeploymentPhaseOutcome.Passed, completed,
                "Deployment completed."));
        }
        return new(this.deploymentId, state, this.startedAt, completed, completed - this.startedAt,
            this.phases.ToImmutableArray(), this.logs.ToImmutableArray())
        {
            ReleaseId = releaseId,
            ArtifactHashes = ImmutableDictionary<string, string>.Empty.Add("payloadSha256", payloadSha256),
            Versions = this.versions.ToImmutableDictionary(StringComparer.Ordinal),
            Checks = this.checks.ToImmutableArray(),
            Rollback = rollback,
            Evidence = this.checks.ToImmutableArray(),
            Manufacturing = manufacturing,
            ReportFormatVersion = manufacturing is null ? 1 : 2,
        };
    }

    private RedactedLogEvent Log(
        DeploymentPhase phase,
        string code,
        string message,
        DeploymentLogLevel level = DeploymentLogLevel.Information) => new(
        this.clock.GetUtcNow(), level, code, redactor.RedactFreeText(message),
        [new("phase", phase.ToString(), false)]);
}
