using Maxiems.Deployer.Core.Transport;
using Maxiems.Deployer.Infrastructure.Deployment;
using Microsoft.VisualStudio.TestTools.UnitTesting;

namespace Maxiems.Deployer.Infrastructure.Tests.Deployment;

[TestClass]
public sealed class OptionalSwayTests
{
    [TestMethod]
    [DataRow(false, false)]
    [DataRow(true, false)]
    [DataRow(false, true)]
    [DataRow(true, true)]
    public async Task PrerequisitesUseExactOptInOperation(bool installSway, bool installChromium)
    {
        var transport = new RecordingTransport();
        var operations = new DeploymentRemoteOperations(transport, TimeSpan.FromMinutes(5));
        await DeploymentEngine.InstallPrerequisitesAsync(operations, installSway, installChromium);
        var expected = new List<string> { "install-prerequisites" };
        if (installSway) expected.Add("install-sway");
        if (installChromium) expected.Add("install-chromium");
        CollectionAssert.AreEqual(expected.ToArray(), transport.Calls.ToArray());
    }

    [TestMethod]
    public async Task PackageFailurePropagatesBeforeCallerCanStageRelease()
    {
        var transport = new RecordingTransport { FailSway = true };
        var operations = new DeploymentRemoteOperations(transport, TimeSpan.FromMinutes(5));
        var error = await Assert.ThrowsExactlyAsync<IOException>(() =>
            DeploymentEngine.InstallPrerequisitesAsync(operations, installSway: true));
        StringAssert.Contains(error.Message, "install-sway");
        Assert.AreEqual(2, transport.Calls.Count);
    }

    [TestMethod]
    public async Task ChromiumFailurePropagatesBeforeReleaseActivation()
    {
        var transport = new RecordingTransport { FailChromium = true };
        var operations = new DeploymentRemoteOperations(transport, TimeSpan.FromMinutes(15));
        var error = await Assert.ThrowsExactlyAsync<IOException>(() =>
            DeploymentEngine.InstallPrerequisitesAsync(operations, installSway: false, installChromium: true));
        StringAssert.Contains(error.Message, "install-chromium");
        Assert.AreEqual(2, transport.Calls.Count);
    }

    private sealed class RecordingTransport : IRemoteCommandTransport
    {
        public List<string> Calls { get; } = [];
        public bool FailSway { get; init; }
        public bool FailChromium { get; init; }
        public Task<RemoteCommandResult> ExecuteAsync(RemoteCommandRequest request,
            CancellationToken cancellationToken = default)
        {
            Assert.AreEqual(RemoteProgram.DeployHelper, request.Program);
            Assert.AreEqual(1, request.Arguments.Length);
            var operation = request.Arguments[0].Value;
            if (operation == "install-chromium")
            {
                Assert.IsTrue(request.Timeout >= TimeSpan.FromMinutes(20),
                    "Transport must cover all online APT and Snap step deadlines.");
            }
            this.Calls.Add(operation);
            return Task.FromResult(new RemoteCommandResult(
                (this.FailSway && operation == "install-sway") || (this.FailChromium && operation == "install-chromium") ? 66 : 0,
                string.Empty, "offline fixture failure", TimeSpan.Zero));
        }
    }
}
