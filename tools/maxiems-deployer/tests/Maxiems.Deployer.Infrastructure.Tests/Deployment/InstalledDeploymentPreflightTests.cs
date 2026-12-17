using System.Net;
using Maxiems.Deployer.Infrastructure.Deployment;
using Maxiems.Deployer.Infrastructure.OpenEms;
using Microsoft.VisualStudio.TestTools.UnitTesting;

namespace Maxiems.Deployer.Infrastructure.Tests.Deployment;

[TestClass]
public sealed class InstalledDeploymentPreflightTests
{
    [TestMethod]
    public async Task LegacyLayoutCannotBeMistakenForFreshEvenWhenResetAuthorized()
    {
        var state = """{"configurationExists":false,"profile":null,"managedBridgesExist":false,"legacyConfigurationExists":true}""";
        var error = await Assert.ThrowsExactlyAsync<InvalidOperationException>(() =>
            InstalledDeploymentPreflight.VerifyAsync(state, DeploymentTargetProfile.Real, DeploymentProfileMigration.None,
                _ => throw new AssertFailedException("No auth or mutation for unsupported legacy layout"),
                CancellationToken.None, resetAdministrator: true));
        StringAssert.Contains(error.Message, "/etc/maxiems/config");
    }

    [TestMethod]
    public void ProbeFailureShowsBoundedSanitizedStderrAndExitCode()
    {
        var error = InstalledDeploymentPreflight.ProbeFailure(new(1, "stdout must not appear", "sudo: command denied\n\u001b" + new string('x', 1000), TimeSpan.Zero));
        StringAssert.Contains(error.Message, "probe exit 1");
        StringAssert.Contains(error.Message, "sudo: command denied");
        Assert.IsFalse(error.Message.Any(char.IsControl));
        Assert.IsFalse(error.Message.Contains("stdout must not appear", StringComparison.Ordinal));
        Assert.IsLessThan(650, error.Message.Length);
    }

    [TestMethod]
    public async Task FreshTargetDoesNotNeedAnExistingApi()
    {
        await InstalledDeploymentPreflight.VerifyAsync(State(false, null, false), DeploymentTargetProfile.Real,
            DeploymentProfileMigration.None, _ => throw new AssertFailedException("Fresh target must not authenticate"), CancellationToken.None);
    }

    [TestMethod]
    public async Task ExplicitResetDoesNotRequireOldPasswordOrRunningApi()
    {
        await InstalledDeploymentPreflight.VerifyAsync(State(true, "real", true), DeploymentTargetProfile.Real,
            DeploymentProfileMigration.None, _ => throw new AssertFailedException("Reset must not authenticate old credentials"),
            CancellationToken.None, resetAdministrator: true);
        Assert.IsTrue(DeploymentEngine.RequiresReleaseTransaction(redeploy: true, quiesceLegacy: false, resetAdministrator: true));
    }

    [TestMethod]
    public async Task ExistingTargetRejectsWrongPasswordBeforeAnyDeployment()
    {
        var calls = 0;
        var error = await Assert.ThrowsExactlyAsync<OpenEmsJsonRpcException>(() =>
            InstalledDeploymentPreflight.VerifyAsync(State(true, "real", true), DeploymentTargetProfile.Real,
                DeploymentProfileMigration.None, _ =>
                {
                    calls++;
                    throw new OpenEmsJsonRpcException("rejected", statusCode: HttpStatusCode.Forbidden);
                }, CancellationToken.None));
        Assert.AreEqual(HttpStatusCode.Forbidden, error.StatusCode);
        Assert.AreEqual(1, calls);
    }

    [TestMethod]
    [DataRow("demo", DeploymentTargetProfile.Real, "--migrate-profile demo-to-real")]
    [DataRow("real", DeploymentTargetProfile.Demo, "--migrate-profile real-to-demo")]
    public async Task ProfileMismatchFailsBeforeAuthentication(string installedProfile, DeploymentTargetProfile target,
        string expectedOption)
    {
        var error = await Assert.ThrowsExactlyAsync<InvalidOperationException>(() =>
            InstalledDeploymentPreflight.VerifyAsync(State(true, installedProfile, true), target,
                DeploymentProfileMigration.None, _ => throw new AssertFailedException("Check profile first"), CancellationToken.None));
        StringAssert.Contains(error.Message, expectedOption);
    }

    [TestMethod]
    [DataRow("demo", DeploymentTargetProfile.Real, DeploymentProfileMigration.DemoToReal)]
    [DataRow("real", DeploymentTargetProfile.Real, DeploymentProfileMigration.DemoToReal)]
    [DataRow("real", DeploymentTargetProfile.Demo, DeploymentProfileMigration.RealToDemo)]
    [DataRow("demo", DeploymentTargetProfile.Demo, DeploymentProfileMigration.RealToDemo)]
    public async Task ExplicitMigrationAuthenticatesBeforeProceeding(string profile, DeploymentTargetProfile target,
        DeploymentProfileMigration migration)
    {
        var authenticated = false;
        await InstalledDeploymentPreflight.VerifyAsync(State(true, profile, true), target,
            migration, _ => { authenticated = true; return Task.CompletedTask; }, CancellationToken.None);
        Assert.IsTrue(authenticated);
    }

    [TestMethod]
    public async Task RealToDemoRequiresAnInstalledProfile()
    {
        var error = await Assert.ThrowsExactlyAsync<InvalidOperationException>(() =>
            InstalledDeploymentPreflight.VerifyAsync(State(false, null, false), DeploymentTargetProfile.Demo,
                DeploymentProfileMigration.RealToDemo, _ => throw new AssertFailedException("Check profile first"),
                CancellationToken.None));
        StringAssert.Contains(error.Message, "real-to-demo migration requires an installed");
    }

    [TestMethod]
    [DataRow(null, true)]
    [DataRow("unknown", false)]
    public async Task UnsafeProfilesFailBeforeAuthentication(string? profile, bool bridges)
    {
        await Assert.ThrowsExactlyAsync<InvalidOperationException>(() =>
            InstalledDeploymentPreflight.VerifyAsync(State(true, profile, bridges), DeploymentTargetProfile.Real,
                DeploymentProfileMigration.None, _ => throw new AssertFailedException("Invalid state must fail first"), CancellationToken.None));
    }

    private static string State(bool exists, string? profile, bool bridges) => System.Text.Json.JsonSerializer.Serialize(new
    {
        configurationExists = exists,
        profile,
        managedBridgesExist = bridges,
    });
}
