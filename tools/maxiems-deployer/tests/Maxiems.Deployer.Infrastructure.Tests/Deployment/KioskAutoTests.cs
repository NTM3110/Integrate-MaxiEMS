using System.IO.Compression;
using Maxiems.Deployer.Core.Transport;
using Maxiems.Deployer.Infrastructure.Deployment;
using Microsoft.VisualStudio.TestTools.UnitTesting;

namespace Maxiems.Deployer.Infrastructure.Tests.Deployment;

[TestClass]
public sealed class KioskAutoTests
{
    private static readonly string[] AutoOrder = ["install-prerequisites", "install-sway", "install-chromium", "runtime-config managed"];
    private static readonly string[] PreserveOrder = ["runtime-config preserve"];
    [TestMethod]
    [DataRow(DeploymentKioskMode.Managed, false, false, false, false)]
    [DataRow(DeploymentKioskMode.Preserve, true, false, true, false)]
    [DataRow(DeploymentKioskMode.Preserve, false, true, false, true)]
    [DataRow(DeploymentKioskMode.Auto, false, false, true, true)]
    [DataRow(DeploymentKioskMode.Auto, true, true, true, true)]
    public void EffectiveDependenciesRespectAutoAndExplicitFlags(DeploymentKioskMode mode,
        bool sway, bool chromium, bool effectiveSway, bool effectiveChromium)
    {
        var request = Request(mode) with { InstallSway = sway, InstallChromium = chromium };
        Assert.AreEqual(mode, request.KioskMode);
        Assert.AreEqual(effectiveSway, request.EffectiveInstallSway);
        Assert.AreEqual(effectiveChromium, request.EffectiveInstallChromium);
        Assert.AreEqual(mode == DeploymentKioskMode.Auto ? DeploymentKioskMode.Managed : mode,
            request.EffectiveKioskMode);
    }

    [TestMethod]
    public async Task AutoUsesExistingDependencyOrderAndManagedRuntimeProtocol()
    {
        var request = Request(DeploymentKioskMode.Auto);
        var transport = new RecordingTransport();
        var operations = new DeploymentRemoteOperations(transport, TimeSpan.FromMinutes(5));
        await DeploymentEngine.InstallPrerequisitesAsync(operations,
            request.EffectiveInstallSway, request.EffectiveInstallChromium);
        await DeploymentEngine.ConfigureRuntimeAsync(operations, request);
        CollectionAssert.AreEqual(AutoOrder,
            transport.Calls.ToArray());
        Assert.AreEqual(DeploymentKioskMode.Auto, request.KioskMode);
    }

    [TestMethod]
    public async Task PreserveRuntimeProtocolRemainsUnchanged()
    {
        var transport = new RecordingTransport();
        await DeploymentEngine.ConfigureRuntimeAsync(
            new DeploymentRemoteOperations(transport, TimeSpan.FromMinutes(5)), Request(DeploymentKioskMode.Preserve));
        CollectionAssert.AreEqual(PreserveOrder, transport.Calls.ToArray());
    }

    [TestMethod]
    [DataRow("", false, false, false, false)]
    [DataRow("# /usr/local/libexec/maxiems-deploy-helper kiosk-refresh", false, false, false, false)]
    [DataRow(" /usr/local/libexec/maxiems-deploy-helper kiosk-refresh, \\", true, true, true, false)]
    [DataRow("/usr/local/libexec/maxiems-deploy-helper kiosk-refresh *", true, true, false, true)]
    [DataRow("/usr/local/libexec/maxiems-deploy-helper kiosk-refresh", true, false, false, true)]
    [DataRow("/usr/local/libexec/maxiems-deploy-helper kiosk-refresh", false, true, false, true)]
    [DataRow("", true, true, false, true)]
    public void ValidatesTheOptionalKioskRefreshProtocol(string rule, bool dispatch, bool operation,
        bool supported, bool rejected)
    {
        var payloadPath = Path.GetTempFileName();
        try
        {
            using (var stream = File.OpenWrite(payloadPath))
            using (var archive = new ZipArchive(stream, ZipArchiveMode.Create))
            {
                WriteEntry(archive, "remote/etc/sudoers.d/maxiems-deployer", rule);
                WriteEntry(archive, "remote/usr/local/libexec/maxiems-deploy-helper",
                    dispatch ? "kiosk-refresh)\nrequire_arg_count 1 \"$#\"\n;;" : "runtime-config)");
                WriteEntry(archive, "remote/usr/local/libexec/maxiems-deploy-ops",
                    operation ? "kiosk-refresh) /usr/local/libexec/maxiems-kiosk-ops --refresh ;;" : "runtime-config)");
            }

            if (rejected)
                Assert.Throws<InvalidDataException>(() => BootstrapPayloadAssets.SupportsKioskRefresh(payloadPath));
            else
                Assert.AreEqual(supported, BootstrapPayloadAssets.SupportsKioskRefresh(payloadPath));
        }
        finally
        {
            File.Delete(payloadPath);
        }
    }

    private static void WriteEntry(ZipArchive archive, string name, string text)
    {
        using var writer = new StreamWriter(archive.CreateEntry(name).Open());
        writer.WriteLine(text);
    }

    private static DeploymentExecutionRequest Request(DeploymentKioskMode mode) =>
        new(new("127.0.0.1", 22), "admin", default, "key", default, default, "payload", null, false, "reports")
        { KioskMode = mode };

    private sealed class RecordingTransport : IRemoteCommandTransport
    {
        public List<string> Calls { get; } = [];
        public Task<RemoteCommandResult> ExecuteAsync(RemoteCommandRequest request,
            CancellationToken cancellationToken = default)
        {
            Assert.AreEqual(RemoteProgram.DeployHelper, request.Program);
            var call = string.Join(' ', request.Arguments.Select(argument => argument.Value));
            Assert.IsFalse(call.Contains("auto", StringComparison.Ordinal));
            if (call == "install-chromium")
                Assert.AreEqual(TimeSpan.FromMinutes(25), request.Timeout);
            this.Calls.Add(call);
            return Task.FromResult(new RemoteCommandResult(0, string.Empty, string.Empty, TimeSpan.Zero));
        }
    }
}
