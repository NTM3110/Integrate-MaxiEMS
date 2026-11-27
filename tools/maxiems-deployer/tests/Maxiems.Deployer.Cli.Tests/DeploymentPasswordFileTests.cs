using System.Runtime.Versioning;
using Maxiems.Deployer.Cli;
using Maxiems.Deployer.Infrastructure.Deployment;
using Microsoft.VisualStudio.TestTools.UnitTesting;

namespace Maxiems.Deployer.Cli.Tests;

[TestClass]
[SupportedOSPlatform("linux")]
public sealed class DeploymentPasswordFileTests
{
    private static CliOptions Options(string directory, string? passwordFile = null) => CliOptions.Parse([
        "deploy", "--host", "fixture.invalid", "--user", "fixture", "--payload", Path.Combine(directory, "payload.zip"),
        "--identity", Path.Combine(directory, "key"), .. passwordFile is null ? Array.Empty<string>() : ["--management-password-file", passwordFile]]);

    [TestMethod]
    public void MissingOptionalFileUsesLegacyPasswordVerification()
    {
        using var directory = new TemporaryDirectory();
        Assert.AreEqual(OpenEmsManagementPasswordMode.VerifyExisting,
            DeploymentPasswordFile.Validate(Options(directory.Path), "current-fixture-password"));
    }

    [TestMethod]
    public void MatchingPrivateFileSelectsResetAndEditableContentsApply()
    {
        using var directory = new TemporaryDirectory();
        var file = Path.Combine(directory.Path, DeploymentPasswordFile.FileName);
        File.WriteAllText(file, "desired-fixture-password\n");
        File.SetUnixFileMode(file, UnixFileMode.UserRead | UnixFileMode.UserWrite);
        Assert.AreEqual(OpenEmsManagementPasswordMode.ResetAdministrator,
            DeploymentPasswordFile.Validate(Options(directory.Path), "desired-fixture-password"));
        Assert.ThrowsExactly<ArgumentException>(() => DeploymentPasswordFile.Validate(Options(directory.Path), "old-fixture-password"));
        File.WriteAllText(file, "replacement-fixture-password\n");
        Assert.AreEqual(OpenEmsManagementPasswordMode.ResetAdministrator,
            DeploymentPasswordFile.Validate(Options(directory.Path), "replacement-fixture-password"));
    }

    [TestMethod]
    public void ReleaseDefaultSelectsAdministratorResetAndRejectsMismatchedInputWithoutLeakingValues()
    {
        using var directory = new TemporaryDirectory();
        var file = Path.Combine(directory.Path, DeploymentPasswordFile.FileName);
        File.WriteAllText(file, "fixture-deploy-27\n");
        File.SetUnixFileMode(file, UnixFileMode.UserRead | UnixFileMode.UserWrite);

        Assert.AreEqual(OpenEmsManagementPasswordMode.ResetAdministrator,
            DeploymentPasswordFile.Validate(Options(directory.Path), "fixture-deploy-27"));
        foreach (var entered in new[] { "", "admin", "previous-private-password" })
        {
            var error = Assert.ThrowsExactly<ArgumentException>(() =>
                DeploymentPasswordFile.Validate(Options(directory.Path), entered));
            Assert.IsFalse(error.Message.Contains("fixture-deploy-27", StringComparison.Ordinal));
            Assert.IsFalse(error.Message.Contains("previous-private-password", StringComparison.Ordinal));
        }
    }

    [TestMethod]
    public void ExplicitOperatorFileTakesPrecedenceOverReleaseDefault()
    {
        using var directory = new TemporaryDirectory();
        var defaultFile = Path.Combine(directory.Path, DeploymentPasswordFile.FileName);
        var operatorFile = Path.Combine(directory.Path, "operator-secret.txt");
        File.WriteAllText(defaultFile, "fixture-deploy-27\n");
        File.WriteAllText(operatorFile, "operator-fixture-password\n");
        File.SetUnixFileMode(defaultFile, UnixFileMode.UserRead | UnixFileMode.UserWrite);
        File.SetUnixFileMode(operatorFile, UnixFileMode.UserRead | UnixFileMode.UserWrite);

        var options = Options(directory.Path, operatorFile);
        Assert.AreEqual(OpenEmsManagementPasswordMode.ResetAdministrator,
            DeploymentPasswordFile.Validate(options, "operator-fixture-password"));
        Assert.ThrowsExactly<ArgumentException>(() => DeploymentPasswordFile.Validate(options, "fixture-deploy-27"));
    }

    [TestMethod]
    public void ExplicitFileMissingOrPublicOrMultilineOrSymlinkIsRejectedLocally()
    {
        using var directory = new TemporaryDirectory();
        var file = Path.Combine(directory.Path, "operator-secret.txt");
        var options = Options(directory.Path, file);
        Assert.ThrowsExactly<ArgumentException>(() => DeploymentPasswordFile.Validate(options, "fixture"));
        File.WriteAllText(file, "fixture");
        File.SetUnixFileMode(file, UnixFileMode.UserRead | UnixFileMode.OtherRead);
        Assert.ThrowsExactly<ArgumentException>(() => DeploymentPasswordFile.Validate(options, "fixture"));
        File.SetUnixFileMode(file, UnixFileMode.UserRead | UnixFileMode.UserWrite);
        File.WriteAllText(file, "fixture\nsecond-line");
        Assert.ThrowsExactly<ArgumentException>(() => DeploymentPasswordFile.Validate(options, "fixture"));
        File.Delete(file);
        File.CreateSymbolicLink(file, Path.Combine(directory.Path, "missing"));
        Assert.ThrowsExactly<ArgumentException>(() => DeploymentPasswordFile.Validate(options, "fixture"));
    }

    private sealed class TemporaryDirectory : IDisposable
    {
        public string Path { get; } = System.IO.Path.Combine(System.IO.Path.GetTempPath(), "maxiems-password-test-" + Guid.NewGuid().ToString("N"));
        public TemporaryDirectory() => Directory.CreateDirectory(this.Path);
        public void Dispose() => Directory.Delete(this.Path, recursive: true);
    }
}
