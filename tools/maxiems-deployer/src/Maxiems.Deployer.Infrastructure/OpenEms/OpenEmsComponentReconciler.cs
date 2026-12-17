using System.Collections.Immutable;
using System.Text.Json;
using System.Text.Json.Nodes;
using Maxiems.Deployer.Core.Contracts;
using static Maxiems.Deployer.Infrastructure.OpenEms.OpenEmsComponentMapping;

namespace Maxiems.Deployer.Infrastructure.OpenEms;

public sealed class OpenEmsComponentReconciler
{
    private const string Rrd4jComponentId = "rrd4j0";
    private const string Rrd4jFactoryPid = "Timedata.Rrd4j";
    private const string EnabledProperty = "enabled";

    private readonly OpenEmsJsonRpcClient client;
    private readonly int readBackAttempts;
    private readonly TimeSpan readBackDelay;
    private readonly int recoveryAttempt;

    public OpenEmsComponentReconciler(
        OpenEmsJsonRpcClient client,
        int readBackAttempts = 120,
        TimeSpan? readBackDelay = null,
        int recoveryAttempt = 20)
    {
        ArgumentNullException.ThrowIfNull(client);
        ArgumentOutOfRangeException.ThrowIfLessThan(readBackAttempts, 1);
        this.client = client;
        this.readBackAttempts = readBackAttempts;
        this.readBackDelay = readBackDelay ?? TimeSpan.FromMilliseconds(500);
        this.recoveryAttempt = recoveryAttempt;
        ArgumentOutOfRangeException.ThrowIfLessThan(this.readBackDelay, TimeSpan.Zero);
        ArgumentOutOfRangeException.ThrowIfLessThan(recoveryAttempt, 1);
    }

    public Task<OpenEmsReconciliationResult> ReconcileAsync(
        ComponentManifest manifest,
        CancellationToken cancellationToken = default) =>
        this.ReconcileCoreAsync(manifest, null, cancellationToken);

    public Task<OpenEmsReconciliationResult> ReconcileAsync(
        ComponentManifest manifest,
        Func<CancellationToken, Task> convergenceRecovery,
        CancellationToken cancellationToken = default)
    {
        ArgumentNullException.ThrowIfNull(convergenceRecovery);
        return this.ReconcileCoreAsync(manifest, convergenceRecovery, cancellationToken);
    }

    public async Task<OpenEmsManagedCheckpoint> CaptureAsync(
        ComponentManifest manifest,
        CancellationToken cancellationToken = default)
    {
        ValidateManifest(manifest);
        var current = await this.client.GetEdgeConfigAsync(cancellationToken).ConfigureAwait(false);
        var entries = ImmutableArray.CreateBuilder<OpenEmsManagedCheckpointEntry>();
        foreach (var desired in manifest.Components)
        {
            var existing = FindExisting(desired, current);
            if (existing is null && desired.UpdateOnly)
            {
                continue;
            }
            entries.Add(new OpenEmsManagedCheckpointEntry(desired.Id, desired.FactoryPid, existing,
                desired.Properties.Select(property => property.Name).ToImmutableArray(),
                AllowsRrd4jRemoval(desired)));
        }
        return new(entries.ToImmutable());
    }

    public async Task RestoreAsync(
        OpenEmsManagedCheckpoint checkpoint,
        CancellationToken cancellationToken = default)
    {
        ArgumentNullException.ThrowIfNull(checkpoint);
        foreach (var entry in checkpoint.Entries.Reverse())
        {
            if (entry.Before is not null)
            {
                if (entry.AllowRrd4jRemoval)
                {
                    await this.RestoreRrd4jAsync(entry.Before, cancellationToken).ConfigureAwait(false);
                    continue;
                }
                await this.client.UpdateComponentAsync(entry.Before.Id,
                    ToRestoredPropertyArray(entry.Before.Properties, entry.ManagedProperties), cancellationToken)
                    .ConfigureAwait(false);
                continue;
            }
            var current = await this.client.GetEdgeConfigAsync(cancellationToken).ConfigureAwait(false);
            var componentId = FindCheckpointComponent(entry, current);
            if (componentId is not null)
            {
                await this.client.DeleteComponentAsync(componentId, cancellationToken).ConfigureAwait(false);
            }
        }
    }

    public async Task VerifyAsync(
        OpenEmsManagedCheckpoint checkpoint,
        CancellationToken cancellationToken = default)
    {
        ArgumentNullException.ThrowIfNull(checkpoint);
        var current = await this.client.GetEdgeConfigAsync(cancellationToken).ConfigureAwait(false);
        foreach (var entry in checkpoint.Entries)
        {
            if (entry.Before is null)
            {
                if (FindCheckpointComponent(entry, current) is not null)
                {
                    throw new OpenEmsReconciliationException(entry.ComponentId ?? entry.FactoryPid, ["presence"]);
                }
                continue;
            }
            if (entry.AllowRrd4jRemoval)
            {
                await this.VerifyRrd4jAsync(entry.Before, current, cancellationToken).ConfigureAwait(false);
                continue;
            }
            if (!current.TryGetValue(entry.Before.Id, out var actual) || !SnapshotsEqual(entry.Before, actual))
            {
                throw new OpenEmsReconciliationException(entry.Before.Id, ["snapshot"]);
            }
        }
    }

    private async Task<OpenEmsReconciliationResult> ReconcileCoreAsync(
        ComponentManifest manifest,
        Func<CancellationToken, Task>? convergenceRecovery,
        CancellationToken cancellationToken)
    {
        ValidateManifest(manifest);

        var before = await client.GetEdgeConfigAsync(cancellationToken).ConfigureAwait(false);
        var rollback = new Stack<RollbackAction>();
        var results = ImmutableArray.CreateBuilder<ComponentUpsertResult>();
        var allowRrd4jRemoval = manifest.Components.Any(AllowsRrd4jRemoval);
        var currentKey = manifest.Components[0].Id ?? manifest.Components[0].FactoryPid;
        var recoveryInvoked = false;
        async Task RecoverOnceAsync(CancellationToken token)
        {
            if (recoveryInvoked || convergenceRecovery is null)
                return;
            recoveryInvoked = true;
            await convergenceRecovery(token).ConfigureAwait(false);
        }
        var recovery = convergenceRecovery is null ? null : (Func<CancellationToken, Task>)RecoverOnceAsync;
        try
        {
            foreach (var desired in manifest.Components)
            {
                currentKey = desired.Id ?? desired.FactoryPid;
                var existing = FindExisting(desired, before);
                if (existing is null)
                {
                    if (desired.UpdateOnly)
                    {
                        results.Add(Result(desired, desired.Id!, ComponentUpsertAction.SkippedMissing));
                        continue;
                    }
                    rollback.Push(new(desired.Id, desired.FactoryPid, null,
                        desired.Properties.Select(property => property.Name).ToImmutableArray()));
                    await client.CreateComponentAsync(desired.FactoryPid, ToPropertyArray(desired, includeId: true),
                        cancellationToken).ConfigureAwait(false);
                    var created = await ReadBackAsync(desired, recovery, cancellationToken).ConfigureAwait(false);
                    results.Add(Result(desired, created.Id, ComponentUpsertAction.Created));
                    continue;
                }

                var differences = HasDifferences(desired, existing);
                if (differences.Count == 0)
                {
                    results.Add(Result(desired, existing.Id, ComponentUpsertAction.Unchanged));
                    continue;
                }

                rollback.Push(new(existing.Id, existing.FactoryPid, existing,
                    desired.Properties.Select(property => property.Name).ToImmutableArray()));
                var properties = ToMigratedPropertyArray(desired);
                if (AllowsRrd4jRemoval(desired))
                {
                    if (!await this.UpdateExistingRrd4jAsync(properties, cancellationToken).ConfigureAwait(false))
                    {
                        results.Add(Result(desired, existing.Id, ComponentUpsertAction.SkippedMissing));
                        continue;
                    }
                }
                else
                {
                    await client.UpdateComponentAsync(existing.Id, properties, cancellationToken).ConfigureAwait(false);
                }
                var updated = await ReadBackAsync(desired, existing, recovery, cancellationToken).ConfigureAwait(false);
                results.Add(updated is null
                    ? Result(desired, existing.Id, ComponentUpsertAction.SkippedMissing)
                    : Result(desired, updated.Id, ComponentUpsertAction.Updated));
            }
            return new(results.ToImmutable());
        }
        catch (Exception exception) when (exception is not OperationCanceledException
            || !cancellationToken.IsCancellationRequested)
        {
            throw await RollBackAndWrapAsync(currentKey, before, rollback, exception, allowRrd4jRemoval)
                .ConfigureAwait(false);
        }
        catch (OperationCanceledException exception)
        {
            throw await RollBackAndWrapAsync(currentKey, before, rollback, exception, allowRrd4jRemoval)
                .ConfigureAwait(false);
        }
    }

    private async Task<OpenEmsComponentSnapshot> ReadBackAsync(
        ComponentDefinition desired,
        Func<CancellationToken, Task>? convergenceRecovery,
        CancellationToken cancellationToken) =>
        await this.ReadBackAsync(desired, null, convergenceRecovery, cancellationToken).ConfigureAwait(false)
        ?? throw new OpenEmsReconciliationException(desired.Id ?? desired.FactoryPid, ["presence"]);

    private async Task<OpenEmsComponentSnapshot?> ReadBackAsync(
        ComponentDefinition desired,
        OpenEmsComponentSnapshot? preserveFrom,
        Func<CancellationToken, Task>? convergenceRecovery,
        CancellationToken cancellationToken)
    {
        List<string> differences = [];
        for (var attempt = 0; attempt < this.readBackAttempts; attempt++)
        {
            var actual = FindExisting(desired,
                await client.GetEdgeConfigAsync(cancellationToken).ConfigureAwait(false));
            if (actual is null && AllowsRrd4jRemoval(desired))
                return null;
            differences = actual is null
                ? desired.Properties.Select(property => property.Name).ToList()
                : preserveFrom is null
                    ? HasDifferences(desired, actual)
                    : HasMigrationDifferences(desired, preserveFrom, actual);
            if (actual is not null && actual.FactoryPid.Equals(desired.FactoryPid, StringComparison.Ordinal)
                && differences.Count == 0)
            {
                return actual;
            }
            if (attempt + 1 == this.recoveryAttempt && convergenceRecovery is not null)
            {
                await convergenceRecovery(cancellationToken).ConfigureAwait(false);
                continue;
            }
            if (attempt < this.readBackAttempts - 1)
            {
                await Task.Delay(this.readBackDelay, cancellationToken).ConfigureAwait(false);
            }
        }
        throw new OpenEmsReconciliationException(desired.Id ?? desired.FactoryPid, differences);
    }

    private async Task<OpenEmsReconciliationException> RollBackAndWrapAsync(
        string currentKey,
        IReadOnlyDictionary<string, OpenEmsComponentSnapshot> before,
        Stack<RollbackAction> rollback,
        Exception failure,
        bool allowRrd4jRemoval)
    {
        var rollbackFailures = new List<Exception>();
        var hadRollbackActions = rollback.Count != 0;
        while (rollback.TryPop(out var action))
        {
            try
            {
                if (action.Before is null)
                {
                    var componentId = await FindCreatedIdAsync(action.ComponentId, action.FactoryPid, before)
                        .ConfigureAwait(false);
                    if (componentId is not null)
                    {
                        await client.DeleteComponentAsync(componentId, CancellationToken.None).ConfigureAwait(false);
                    }
                }
                else if (allowRrd4jRemoval && IsManagedRrd4j(action.Before))
                {
                    await this.RestoreRrd4jAsync(action.Before, CancellationToken.None).ConfigureAwait(false);
                }
                else
                {
                    await client.UpdateComponentAsync(action.ComponentId!,
                        ToRestoredPropertyArray(action.Before.Properties, action.ManagedProperties),
                        CancellationToken.None).ConfigureAwait(false);
                }
            }
            catch (Exception exception)
            {
                rollbackFailures.Add(exception);
            }
        }
        if (hadRollbackActions)
        {
            try
            {
                await VerifySnapshotAsync(before, allowRrd4jRemoval).ConfigureAwait(false);
            }
            catch (Exception exception)
            {
                rollbackFailures.Add(exception);
            }
        }
        var rollbackFailure = rollbackFailures.Count == 0 ? null : new AggregateException(rollbackFailures);

        var key = failure is OpenEmsReconciliationException reconciliation
            ? reconciliation.ComponentKey
            : currentKey;
        var differences = failure is OpenEmsReconciliationException typed
            ? typed.DifferingProperties
            : Array.Empty<string>();
        return new(key, differences, failure, rollbackFailure);
    }

    private async Task VerifySnapshotAsync(
        IReadOnlyDictionary<string, OpenEmsComponentSnapshot> expected,
        bool allowRrd4jRemoval)
    {
        var actual = await client.GetEdgeConfigAsync(CancellationToken.None).ConfigureAwait(false);
        var removedRrd4jCount = allowRrd4jRemoval
            && expected.TryGetValue(Rrd4jComponentId, out var rrd4j) && IsManagedRrd4j(rrd4j)
            && !actual.ContainsKey(Rrd4jComponentId) ? 1 : 0;
        if (actual.Count != expected.Count - removedRrd4jCount)
        {
            throw new OpenEmsJsonRpcException("Rollback component count does not match the pre-run snapshot.");
        }
        foreach (var component in expected)
        {
            if (allowRrd4jRemoval && IsManagedRrd4j(component.Value))
            {
                await this.VerifyRrd4jAsync(component.Value, actual, CancellationToken.None).ConfigureAwait(false);
                continue;
            }
            if (!actual.TryGetValue(component.Key, out var restored)
                || !SnapshotsEqual(component.Value, restored))
            {
                throw new OpenEmsJsonRpcException(
                    $"Rollback did not restore component '{component.Key}' to its pre-run snapshot.");
            }
        }
    }

    private static bool AllowsRrd4jRemoval(ComponentDefinition desired) =>
        desired.UpdateOnly && desired.Id == Rrd4jComponentId && desired.FactoryPid == Rrd4jFactoryPid
        && desired.Properties.Length == 1 && desired.Properties[0] is
            { Name: EnabledProperty, Value: ComponentBooleanValue { Value: false } };

    private static bool IsManagedRrd4j(OpenEmsComponentSnapshot component) =>
        component.Id == Rrd4jComponentId && component.FactoryPid == Rrd4jFactoryPid;

    private async Task<bool> UpdateExistingRrd4jAsync(JsonArray properties, CancellationToken cancellationToken)
    {
        try
        {
            await this.client.UpdateComponentAsync(Rrd4jComponentId, properties, cancellationToken).ConfigureAwait(false);
            return true;
        }
        catch (OpenEmsJsonRpcException)
        {
            // A concurrent Felix deletion can race the previous read. Only confirmed absence is harmless.
            var current = await this.client.GetEdgeConfigAsync(cancellationToken).ConfigureAwait(false);
            if (!current.ContainsKey(Rrd4jComponentId))
                return false;
            throw;
        }
    }

    private async Task RestoreRrd4jAsync(OpenEmsComponentSnapshot before, CancellationToken cancellationToken)
    {
        var current = await this.client.GetEdgeConfigAsync(cancellationToken).ConfigureAwait(false);
        if (Rrd4jCheckpointMatches(before, current))
            return;
        if (!IsManagedRrd4j(current[Rrd4jComponentId]))
            throw new OpenEmsReconciliationException(Rrd4jComponentId, ["factoryPid"]);

        var enabled = new Dictionary<string, JsonElement>();
        if (before.Properties.TryGetValue(EnabledProperty, out var previousValue))
            enabled.Add(EnabledProperty, previousValue);
        await this.UpdateExistingRrd4jAsync(ToRestoredPropertyArray(enabled, [EnabledProperty]), cancellationToken)
            .ConfigureAwait(false);
    }

    private async Task VerifyRrd4jAsync(
        OpenEmsComponentSnapshot before,
        IReadOnlyDictionary<string, OpenEmsComponentSnapshot> current,
        CancellationToken cancellationToken)
    {
        for (var attempt = 0; attempt < this.readBackAttempts; attempt++)
        {
            if (Rrd4jCheckpointMatches(before, current))
                return;
            if (attempt < this.readBackAttempts - 1)
            {
                await Task.Delay(this.readBackDelay, cancellationToken).ConfigureAwait(false);
                current = await this.client.GetEdgeConfigAsync(cancellationToken).ConfigureAwait(false);
            }
        }
        throw new OpenEmsReconciliationException(Rrd4jComponentId,
            IsManagedRrd4j(current[Rrd4jComponentId]) ? [EnabledProperty] : ["factoryPid"]);
    }

    private static bool Rrd4jCheckpointMatches(
        OpenEmsComponentSnapshot before,
        IReadOnlyDictionary<string, OpenEmsComponentSnapshot> current) =>
        !current.TryGetValue(Rrd4jComponentId, out var actual)
        || (IsManagedRrd4j(actual) && JsonElement.DeepEquals(EffectiveRrd4jEnabled(before), EffectiveRrd4jEnabled(actual)));

    private static JsonElement EffectiveRrd4jEnabled(OpenEmsComponentSnapshot component) =>
        component.Properties.TryGetValue(EnabledProperty, out var value) && value.ValueKind != JsonValueKind.Null
            ? value
            : JsonSerializer.SerializeToElement(true); // Timedata.Rrd4j metatype default

    private async Task<string?> FindCreatedIdAsync(
        string? expectedId,
        string factoryPid,
        IReadOnlyDictionary<string, OpenEmsComponentSnapshot> before)
    {
        var current = await client.GetEdgeConfigAsync(CancellationToken.None).ConfigureAwait(false);
        if (expectedId is not null)
        {
            return !before.ContainsKey(expectedId) && current.TryGetValue(expectedId, out var expected)
                && expected.FactoryPid.Equals(factoryPid, StringComparison.Ordinal)
                    ? expectedId
                    : null;
        }
        var created = current.Values.Where(component =>
            component.FactoryPid.Equals(factoryPid, StringComparison.Ordinal) && !before.ContainsKey(component.Id)).ToArray();
        return created.Length switch
        {
            0 => null,
            1 => created[0].Id,
            _ => throw new OpenEmsJsonRpcException("Unable to identify one created component for rollback."),
        };
    }

    private sealed record RollbackAction(
        string? ComponentId,
        string FactoryPid,
        OpenEmsComponentSnapshot? Before,
        ImmutableArray<string> ManagedProperties);
}
