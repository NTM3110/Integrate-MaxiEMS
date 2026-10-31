namespace Maxiems.Deployer.Infrastructure.OpenEms;

public interface IOpenEmsBootstrapStore
{
    Task<bool> ConfigurationExistsAsync(CancellationToken cancellationToken);

    Task UpdateAdministratorAsync(
        IReadOnlyCollection<OpenEmsBootstrapFile> files,
        CancellationToken cancellationToken);

    Task InstallFreshAsync(
        IReadOnlyCollection<OpenEmsBootstrapFile> files,
        CancellationToken cancellationToken);
}

public enum OpenEmsBootstrapDisposition
{
    Created,
    PreservedExisting,
    UpdatedAdministrator,
}

public sealed class OpenEmsBootstrapCoordinator(
    IOpenEmsBootstrapStore store,
    IBootstrapEntropy? entropy = null)
{
    public Task<OpenEmsBootstrapDisposition> EnsureAsync(
        ReadOnlyMemory<char> deploymentAdministratorPassword,
        CancellationToken cancellationToken = default) => EnsureAsync(deploymentAdministratorPassword, false, cancellationToken);

    public async Task<OpenEmsBootstrapDisposition> EnsureAsync(
        ReadOnlyMemory<char> deploymentAdministratorPassword,
        bool resetAdministrator,
        CancellationToken cancellationToken = default)
    {
        if (await store.ConfigurationExistsAsync(cancellationToken).ConfigureAwait(false))
        {
            if (!resetAdministrator)
            {
                return OpenEmsBootstrapDisposition.PreservedExisting;
            }
            var replacement = OpenEmsBootstrapConfiguration.Create(deploymentAdministratorPassword.Span, entropy);
            await store.UpdateAdministratorAsync(replacement.Files, cancellationToken).ConfigureAwait(false);
            return OpenEmsBootstrapDisposition.UpdatedAdministrator;
        }

        var configuration = OpenEmsBootstrapConfiguration.Create(
            deploymentAdministratorPassword.Span,
            entropy);
        await store.InstallFreshAsync(configuration.Files, cancellationToken).ConfigureAwait(false);
        return OpenEmsBootstrapDisposition.Created;
    }
}
