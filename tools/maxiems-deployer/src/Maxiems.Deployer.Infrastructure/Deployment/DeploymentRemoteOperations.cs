using System.Collections.Immutable;
using Maxiems.Deployer.Core.Transport;

namespace Maxiems.Deployer.Infrastructure.Deployment;

internal sealed class DeploymentRemoteOperations(IRemoteCommandTransport transport, TimeSpan timeout)
{
    public Task<string> RunAsync(
        string operation,
        IEnumerable<string>? arguments = null,
        CancellationToken cancellationToken = default)
    {
        return RunAsync(operation, arguments, null, null, cancellationToken);
    }

    public async Task<string> RunAsync(
        string operation,
        IEnumerable<string>? arguments,
        TimeSpan? timeoutOverride,
        Action<HelperTaskProgress>? progress = null,
        CancellationToken cancellationToken = default)
    {
        var protocol = progress is not null && HelperProgressProtocol.Supports(operation)
            ? new HelperProgressProtocol(operation, progress) : null;
        var values = new[] { operation }.Concat(arguments ?? []);
        var request = new RemoteCommandRequest(RemoteProgram.DeployHelper,
            values.Select(value => new RemoteArgument(value)).ToImmutableArray(), timeoutOverride ?? timeout)
        {
            ProgressLineReceived = protocol is null ? null : protocol.Receive,
        };
        RemoteCommandResult result;
        try
        {
            result = await transport.ExecuteAsync(request, cancellationToken).ConfigureAwait(false);
        }
        catch
        {
            protocol?.Failed();
            throw;
        }
        if (result.ExitCode != 0)
        {
            protocol?.Failed();
            // Package operations may print credentialed repository URLs. Keep their
            // raw diagnostics out of operator progress and deployment reports.
            var detail = protocol is null ? result.StandardError.Trim()
                : "See the failed task above; inspect target package diagnostics.";
            if (detail.Length > 4096)
                detail = detail[^4096..];
            throw new IOException($"Deployment helper operation '{operation}' failed with exit {result.ExitCode}: {detail}");
        }
        return result.StandardOutput.Trim();
    }
}
