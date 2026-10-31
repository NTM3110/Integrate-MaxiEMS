using Maxiems.Deployer.Core.Contracts;
using Maxiems.Deployer.Core.Security;
using Maxiems.Deployer.Infrastructure.Deployment;
using Microsoft.VisualStudio.TestTools.UnitTesting;

namespace Maxiems.Deployer.Infrastructure.Tests.Deployment;

[TestClass]
public sealed class DeploymentFailureRecoveryTests
{
    private static readonly string[] ResetOrder = ["restore-components", "verify-components", "restore-credentials-and-release"];
    private static readonly string[] LegacyOrder = ["restore-components", "abort-release", "api-readiness", "verify-components"];
    [TestMethod]
    public async Task PasswordResetVerifiesComponentsBeforeRestoringUnknownOldPassword()
    {
        var calls = new List<string>();
        var newPasswordAccepted = true;
        var result = await DeploymentFailureRecovery.RecoverWithActionsAsync("previous", true, true,
            () => { Assert.IsTrue(newPasswordAccepted); calls.Add("restore-components"); return Task.CompletedTask; },
            () => { Assert.IsTrue(newPasswordAccepted, "New password cannot authenticate after abort"); calls.Add("verify-components"); return Task.CompletedTask; },
            () => { newPasswordAccepted = false; calls.Add("restore-credentials-and-release"); return Task.CompletedTask; },
            _ => throw new AssertFailedException("Do not authenticate using the new password after credential rollback"),
            Run(), resetAdministrator: true);

        Assert.AreEqual(DeploymentFinalState.RolledBack, result.State);
        CollectionAssert.AreEqual(ResetOrder, calls);
        Assert.IsFalse(newPasswordAccepted);
    }

    [TestMethod]
    [DataRow(false)]
    [DataRow(true)]
    public async Task ComponentFailureStillRestoresCredentialsAndReportsFailure(bool verificationFails)
    {
        var credentialsRestored = false;
        var result = await DeploymentFailureRecovery.RecoverWithActionsAsync("previous", true, true,
            () => verificationFails ? Task.CompletedTask : throw new IOException("restore failed"),
            () => throw new IOException("verification failed"),
            () => { credentialsRestored = true; return Task.CompletedTask; },
            _ => throw new AssertFailedException("No post-abort API request"), Run(), resetAdministrator: true);

        Assert.IsTrue(credentialsRestored);
        Assert.AreEqual(DeploymentFinalState.Failed, result.State);
        StringAssert.Contains(result.Audit!.Summary, verificationFails ? "verification failed" : "restore failed");
    }

    [TestMethod]
    public async Task LegacyPasswordModeStillVerifiesAfterReleaseRestart()
    {
        var calls = new List<string>();
        var result = await DeploymentFailureRecovery.RecoverWithActionsAsync("previous", true, true,
            () => { calls.Add("restore-components"); return Task.CompletedTask; },
            () => { calls.Add("verify-components"); return Task.CompletedTask; },
            () => { calls.Add("abort-release"); return Task.CompletedTask; },
            restored => { Assert.IsTrue(restored); calls.Add("api-readiness"); return Task.CompletedTask; }, Run());

        Assert.AreEqual(DeploymentFinalState.RolledBack, result.State);
        CollectionAssert.AreEqual(LegacyOrder, calls);
    }

    [TestMethod]
    public async Task CredentialRollbackFailureIsNotReportedAsSuccessful()
    {
        var result = await DeploymentFailureRecovery.RecoverWithActionsAsync("previous", true, false,
            null, null, () => throw new IOException("credential restore failed"), null, Run(), resetAdministrator: true);
        Assert.AreEqual(DeploymentFinalState.Failed, result.State);
        StringAssert.Contains(result.Audit!.Summary, "credential restore failed");
    }

    private static DeploymentRunBuilder Run() => new(new ReleaseId("20261005061447-123456abcdef"), new SecretRedactor(), null);
}
