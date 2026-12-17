using Maxiems.Deployer.Core.Contracts;
using Maxiems.Deployer.Core.Transport;
using Maxiems.Deployer.Infrastructure.Deployment;
using Maxiems.Deployer.Infrastructure.Ssh;
using Microsoft.VisualStudio.TestTools.UnitTesting;
using Renci.SshNet;

namespace Maxiems.Deployer.Infrastructure.Tests.Deployment;

[TestClass]
public sealed class SshBootstrapAuthenticationTests
{
    [TestMethod]
    public void TemporaryPasswordSelectsPasswordAuthenticationWithoutReadingKey()
    {
        var options = Options("one-time-password".AsMemory(), "missing-key.pem");

        var connection = SshBootstrapSession.CreateConnectionInfo(options);

        Assert.IsInstanceOfType<PasswordConnectionInfo>(connection);
    }

    [TestMethod]
    public void SudoCommandNeverContainsThePassword()
    {
        const string password = "one-time-password";
        var command = SshBootstrapSession.BuildSudoCommand(
            "/tmp/bootstrap/maxiems-bootstrap-helper install-layout /tmp/bootstrap", usePassword: true);

        Assert.IsFalse(command.Contains(password, StringComparison.Ordinal));
        StringAssert.Contains(command, "sudo -S -p '' --");
    }

    [TestMethod]
    public void LocalBootstrapUsesRootOwnedFixedHelperWhileRemoteUsesStagedHelper()
    {
        const string staging = "/tmp/maxiems-bootstrap-0123456789abcdef0123456789abcdef";
        Assert.AreEqual(
            $"/usr/local/libexec/maxiems-local-bootstrap-helper install-layout {staging}",
            SshBootstrapSession.BuildBootstrapHelperCommand(staging, localBootstrap: true));
        Assert.AreEqual(
            $"{staging}/maxiems-bootstrap-helper install-layout {staging}",
            SshBootstrapSession.BuildBootstrapHelperCommand(staging, localBootstrap: false));
    }

    [TestMethod]
    public void WorkerPreflightVerifiesSudoThroughStandardInputWhileKeyModeRemainsNonInteractive()
    {
        var request = new RemoteCommandRequest(RemoteProgram.SudoProbe, [], TimeSpan.FromSeconds(5));

        var workerCommand = SshBootstrapSession.EncodeCommand(request, usePasswordSudo: true);
        var technicianCommand = SshBootstrapSession.EncodeCommand(request, usePasswordSudo: false);

        Assert.AreEqual("/usr/bin/sudo -S -p '' -- /usr/bin/true", workerCommand);
        Assert.AreEqual("/usr/bin/sudo -n /usr/bin/true", technicianCommand);
    }

    [TestMethod]
    public void InstalledStateProbeUsesOnlyFixedReadOnlyCommandsAndPasswordSudoViaStdin()
    {
        var request = new RemoteCommandRequest(RemoteProgram.InstalledDeploymentProbe, [], TimeSpan.FromSeconds(5));
        var password = SshBootstrapSession.EncodeCommand(request, usePasswordSudo: true);
        var key = SshBootstrapSession.EncodeCommand(request, usePasswordSudo: false);
        StringAssert.StartsWith(password, "/usr/bin/sudo -S -p '' -- /bin/sh");
        StringAssert.StartsWith(key, "/usr/bin/sudo -n /bin/sh");
        Assert.IsFalse(password.Contains("systemctl", StringComparison.Ordinal));
        Assert.IsFalse(password.Contains("install", StringComparison.Ordinal));
        Assert.ThrowsExactly<ArgumentException>(() => RemoteCommandEncoder.Encode(new(
            RemoteProgram.InstalledDeploymentProbe, [new("injected")], TimeSpan.FromSeconds(5))));
    }

    [TestMethod]
    public void LocalInstalledProbeUsesOnlyExactRootHelperVerbAndRejectsArguments()
    {
        var request = new RemoteCommandRequest(RemoteProgram.InstalledDeploymentProbe, [], TimeSpan.FromSeconds(5));
        Assert.AreEqual("/usr/bin/sudo -n /usr/local/libexec/maxiems-local-bootstrap-helper inspect-installed",
            SshBootstrapSession.EncodeCommand(request, usePasswordSudo: false, localBootstrap: true));
        Assert.ThrowsExactly<ArgumentException>(() => SshBootstrapSession.EncodeCommand(new(
            RemoteProgram.InstalledDeploymentProbe, [new("injected")], TimeSpan.FromSeconds(5)),
            usePasswordSudo: false, localBootstrap: true));
    }

    [TestMethod]
    public void ManifestRequiresModbusOnlyForAModbusFactoryOrPort502()
    {
        var standard = new ComponentManifest(1, [new("Controller.Other", "other0", [])]);
        var modbus = new ComponentManifest(1, [new("Controller.Api.ModbusTcp.ReadOnly", "modbus0", [])]);

        Assert.IsFalse(DeploymentEngine.ManifestRequiresModbus(null));
        Assert.IsFalse(DeploymentEngine.ManifestRequiresModbus(standard));
        Assert.IsTrue(DeploymentEngine.ManifestRequiresModbus(modbus));
    }

    [TestMethod]
    public void LegacyServiceForcesARecoverableTransactionEvenForSameRelease()
    {
        Assert.IsTrue(DeploymentEngine.ShouldQuiesceLegacy(active: true, enabled: false));
        Assert.IsTrue(DeploymentEngine.ShouldQuiesceLegacy(active: false, enabled: true));
        Assert.IsTrue(DeploymentEngine.RequiresReleaseTransaction(redeploy: true, quiesceLegacy: true));
        Assert.IsFalse(DeploymentEngine.RequiresReleaseTransaction(redeploy: true, quiesceLegacy: false));
        Assert.IsTrue(DeploymentEngine.RequiresReleaseTransaction(redeploy: false, quiesceLegacy: false));
        Assert.IsTrue(DeploymentEngine.RequiresReleaseTransaction(redeploy: true, quiesceLegacy: false, profileMigration: true));
        Assert.IsTrue(DeploymentEngine.RequiresReleaseTransaction(redeploy: true, quiesceLegacy: false, installBootLogos: true));
    }

    [TestMethod]
    public void RecoveryReconnectRemainsRequiredWhenTheRebootSessionIsDisconnected()
    {
        Assert.IsTrue(DeploymentEngine.RequiresRecoveryConnection(
            transactionActive: true,
            hasComponentCheckpoint: false));
        Assert.IsTrue(DeploymentEngine.RequiresRecoveryConnection(
            transactionActive: false,
            hasComponentCheckpoint: true));
        Assert.IsFalse(DeploymentEngine.RequiresRecoveryConnection(
            transactionActive: false,
            hasComponentCheckpoint: false));
    }

    [TestMethod]
    public void SftpModesUseTheDecimalOctalNotationRequiredBySshNet()
    {
        Assert.AreEqual(SshBootstrapSession.SshDirectoryMode,
            short.Parse("700", System.Globalization.CultureInfo.InvariantCulture));
        Assert.AreEqual(SshBootstrapSession.AuthorizedKeysMode,
            short.Parse("600", System.Globalization.CultureInfo.InvariantCulture));
    }

    private static SshTransportOptions Options(ReadOnlyMemory<char> bootstrapPassword, string privateKeyPath) => new(
        new HostEndpoint("edge.fixture.test", 22),
        "worker",
        bootstrapPassword,
        privateKeyPath,
        ReadOnlyMemory<char>.Empty,
        TimeSpan.FromSeconds(5),
        TimeSpan.FromSeconds(5));
}
