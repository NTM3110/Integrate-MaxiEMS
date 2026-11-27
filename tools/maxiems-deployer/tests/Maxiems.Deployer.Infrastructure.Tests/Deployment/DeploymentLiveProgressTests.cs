using System.Collections.Concurrent;
using System.Text;
using System.Threading.Channels;
using Maxiems.Deployer.Core.Contracts;
using Maxiems.Deployer.Core.Security;
using Maxiems.Deployer.Core.Transport;
using Maxiems.Deployer.Infrastructure.Deployment;
using Maxiems.Deployer.Infrastructure.Ssh;
using Microsoft.VisualStudio.TestTools.UnitTesting;

namespace Maxiems.Deployer.Infrastructure.Tests.Deployment;

[TestClass]
public sealed class DeploymentLiveProgressTests
{
    [TestMethod]
    public async Task ActualSshNetPipeDeliversShortMarkerWithoutWaitingForChannelClose()
    {
        // Exercise the dependency's blocking pipe, not only an async test stream.
        var pipeType = typeof(Renci.SshNet.SshCommand).Assembly.GetType("Renci.SshNet.Common.PipeStream", throwOnError: true)!;
        using var stream = (Stream)Activator.CreateInstance(pipeType, nonPublic: true)!;
        var received = new TaskCompletionSource<string>(TaskCreationOptions.RunContinuationsAsynchronously);
        using var cancellation = new CancellationTokenSource(TimeSpan.FromSeconds(5));
        var drain = Task.Run(() => BoundedRemoteOutput.ReadAsync(stream, line => received.TrySetResult(line), cancellation.Token));
        try
        {
            var bytes = Encoding.UTF8.GetBytes("MAXIEMS_PROGRESS_V1|offline-cache|Running\n");
            stream.Write(bytes);
            Assert.AreEqual("MAXIEMS_PROGRESS_V1|offline-cache|Running", await received.Task.WaitAsync(cancellation.Token));
            Assert.IsFalse(drain.IsCompleted);
        }
        finally
        {
            stream.Dispose();
            cancellation.Cancel();
            try
            {
                await drain.WaitAsync(TimeSpan.FromSeconds(5));
            }
            catch (OperationCanceledException)
            {
            }
            catch (ObjectDisposedException)
            {
            }
        }
    }

    [TestMethod]
    public async Task DelayedStreamReportsCompleteMarkerBeforeRemoteEofAndBoundsOutput()
    {
        using var stream = new DelayedStream();
        var received = new TaskCompletionSource<string>(TaskCreationOptions.RunContinuationsAsynchronously);
        var drain = BoundedRemoteOutput.ReadAsync(stream, line => received.TrySetResult(line), CancellationToken.None);
        stream.Send("noise password=secret\nMAXIEMS_PROGRESS_V1|offline-");
        Assert.IsFalse(received.Task.IsCompleted);
        stream.Send("cache|Running\n");
        Assert.AreEqual("MAXIEMS_PROGRESS_V1|offline-cache|Running",
            await received.Task.WaitAsync(TimeSpan.FromSeconds(5)));
        Assert.IsFalse(drain.IsCompleted, "Progress must arrive while the remote channel is still open.");
        stream.Send(new string('x', 100000) + "\n");
        stream.Finish();
        Assert.AreEqual(BoundedRemoteOutput.CaptureLimit, (await drain).Length);
    }

    [TestMethod]
    public async Task OversizedOrUnterminatedLinesCannotBecomeProgressRecords()
    {
        using var stream = new MemoryStream(Encoding.UTF8.GetBytes(
            "MAXIEMS_PROGRESS_V1|" + new string('x', 10000) + "\nMAXIEMS_PROGRESS_V1|offline-cache|Running"));
        var lines = new List<string>();
        await BoundedRemoteOutput.ReadAsync(stream, lines.Add, CancellationToken.None);
        Assert.AreEqual(0, lines.Count);
    }

    [TestMethod]
    public async Task FakeRemoteReportsTaskWhileCommandIsRunningAndFailureCannotPassPhase()
    {
        var events = new ConcurrentQueue<DeploymentExecutionEvent>();
        var run = CreateRun(events);
        var transport = new DelayedTransport();
        var operations = new DeploymentRemoteOperations(transport, TimeSpan.FromSeconds(30));
        var execution = run.PhaseAsync(DeploymentPhase.InstallPrerequisites,
            () => operations.RunAsync("install-prerequisites", null, null,
                update => run.TaskProgress(DeploymentPhase.InstallPrerequisites, update)));
        await transport.Started.Task.WaitAsync(TimeSpan.FromSeconds(5));
        Assert.IsTrue(events.Any(value => value.TaskId == "backend-packages"
            && value.TaskOutcome == DeploymentPhaseOutcome.Running));
        Assert.IsFalse(execution.IsCompleted);
        Assert.IsFalse(events.Any(value => value.Outcome == DeploymentPhaseOutcome.Passed));
        transport.Finish.TrySetResult(new(66, "", "password=super-secret failure", TimeSpan.Zero));
        await Assert.ThrowsExactlyAsync<IOException>(() => execution);
        Assert.IsTrue(events.Any(value => value.TaskOutcome == DeploymentPhaseOutcome.Failed));
        Assert.AreEqual(DeploymentPhaseOutcome.Failed, events.Last().Outcome);
        Assert.IsFalse(events.Any(value => value.OperatorMessage?.Contains("super-secret") == true));
        var record = run.Finish(DeploymentFinalState.Failed, "hash");
        Assert.IsTrue(record.Logs.Any(value => value.EventCode == "task.running"));
        Assert.IsFalse(record.Logs.Any(value => value.Message.Contains("super-secret")));
    }

    [TestMethod]
    [DataRow(false)]
    [DataRow(true)]
    public async Task HeartbeatShowsElapsedWhileBlockedAndStopsBeforeTerminalEvent(bool cancel)
    {
        var events = new ConcurrentQueue<DeploymentExecutionEvent>();
        var heartbeat = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        var run = new DeploymentRunBuilder(new("20261013010000-123456abcdef"), new(), value =>
        {
            events.Enqueue(value);
            if (value.Elapsed is not null)
            {
                heartbeat.TrySetResult();
            }
        }, heartbeatInterval: TimeSpan.FromMilliseconds(20));
        using var cancellation = new CancellationTokenSource();
        var finish = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        var execution = run.PhaseAsync(DeploymentPhase.StageRelease,
            () => finish.Task.WaitAsync(cancellation.Token));
        await heartbeat.Task.WaitAsync(TimeSpan.FromSeconds(5));
        Assert.IsFalse(execution.IsCompleted);
        Assert.IsTrue(events.Any(value => value.Elapsed > TimeSpan.Zero));
        StringAssert.Contains(events.First().OperatorMessage, "Tasks:");
        if (cancel)
        {
            cancellation.Cancel();
            await Assert.ThrowsExactlyAsync<TaskCanceledException>(() => execution);
        }
        else
        {
            finish.SetResult();
            await execution;
        }
        var count = events.Count;
        await Task.Delay(80);
        Assert.AreEqual(count, events.Count, "Timer must be disposed/awaited before returning.");
        Assert.AreEqual(cancel ? DeploymentPhaseOutcome.Failed : DeploymentPhaseOutcome.Passed, events.Last().Outcome);
    }

    [TestMethod]
    public async Task CancellationPropagatesAndMarksActiveTaskFailed()
    {
        var updates = new List<HelperTaskProgress>();
        var transport = new DelayedTransport();
        using var cancellation = new CancellationTokenSource();
        var operation = new DeploymentRemoteOperations(transport, TimeSpan.FromSeconds(30))
            .RunAsync("install-prerequisites", null, null, updates.Add, cancellation.Token);
        await transport.Started.Task;
        cancellation.Cancel();
        await Assert.ThrowsExactlyAsync<TaskCanceledException>(() => operation);
        Assert.AreEqual(DeploymentPhaseOutcome.Failed, updates.Last().Outcome);
    }

    [TestMethod]
    public async Task NonProgressReadbackRetainsExactOutputAndDoesNotOptIntoStreaming()
    {
        var transport = new DelayedTransport();
        var operation = new DeploymentRemoteOperations(transport, TimeSpan.FromSeconds(30)).RunAsync("current-release");
        await transport.Started.Task;
        Assert.IsNull(transport.Request!.ProgressLineReceived);
        transport.Finish.SetResult(new(0, "release-id\n", "", TimeSpan.Zero));
        Assert.AreEqual("release-id", await operation);
    }

    [TestMethod]
    public void ProtocolAllowlistRejectsSecretFreeTextForgedStatesAndDuplicateFlood()
    {
        var updates = new List<HelperTaskProgress>();
        var protocol = new HelperProgressProtocol("install-prerequisites", updates.Add);
        protocol.Receive("password=secret");
        protocol.Receive("MAXIEMS_PROGRESS_V1|unknown-secret|Running");
        protocol.Receive("MAXIEMS_PROGRESS_V1|backend-packages|Passed");
        protocol.Receive("MAXIEMS_PROGRESS_V1|backend-packages|1");
        protocol.Receive("MAXIEMS_PROGRESS_V1|backend-packages|Running|secret");
        protocol.Receive("MAXIEMS_PROGRESS_V1|backend-packages|Running");
        for (var i = 0; i < 10000; i++)
        {
            protocol.Receive("MAXIEMS_PROGRESS_V1|backend-packages|Running");
        }
        protocol.Receive("MAXIEMS_PROGRESS_V1|backend-packages|Passed");
        protocol.Receive("MAXIEMS_PROGRESS_V1|backend-packages|Running");
        Assert.AreEqual(2, updates.Count);
        StringAssert.Contains(updates[0].Message, "[2/4]");
        Assert.IsFalse(updates.Any(value => value.Message.Contains("secret")));
    }

    private static DeploymentRunBuilder CreateRun(ConcurrentQueue<DeploymentExecutionEvent> events) =>
        new(new("20261013010000-123456abcdef"),
            new SecretRedactor([new("password", "super-secret")]), events.Enqueue);

    private sealed class DelayedTransport : IRemoteCommandTransport
    {
        public TaskCompletionSource Started { get; } = new(TaskCreationOptions.RunContinuationsAsynchronously);
        public TaskCompletionSource<RemoteCommandResult> Finish { get; } = new(TaskCreationOptions.RunContinuationsAsynchronously);
        public RemoteCommandRequest? Request { get; private set; }
        public async Task<RemoteCommandResult> ExecuteAsync(RemoteCommandRequest request, CancellationToken cancellationToken = default)
        {
            this.Request = request;
            request.ProgressLineReceived?.Invoke("MAXIEMS_PROGRESS_V1|backend-packages|Running");
            this.Started.TrySetResult();
            return await this.Finish.Task.WaitAsync(cancellationToken);
        }
    }

    private sealed class DelayedStream : Stream
    {
        private readonly Channel<byte[]> channel = Channel.CreateUnbounded<byte[]>();
        private byte[]? current;
        private int offset;
        public void Send(string value) => this.channel.Writer.TryWrite(Encoding.UTF8.GetBytes(value));
        public void Finish() => this.channel.Writer.TryComplete();
        public override async ValueTask<int> ReadAsync(Memory<byte> buffer, CancellationToken cancellationToken = default)
        {
            if (this.current is null || this.offset == this.current.Length)
            {
                if (!await this.channel.Reader.WaitToReadAsync(cancellationToken))
                {
                    return 0;
                }
                this.current = await this.channel.Reader.ReadAsync(cancellationToken);
                this.offset = 0;
            }
            var count = Math.Min(buffer.Length, this.current.Length - this.offset);
            this.current.AsMemory(this.offset, count).CopyTo(buffer);
            this.offset += count;
            return count;
        }
        public override bool CanRead => true;
        public override bool CanSeek => false;
        public override bool CanWrite => false;
        public override long Length => throw new NotSupportedException();
        public override long Position { get => throw new NotSupportedException(); set => throw new NotSupportedException(); }
        public override int Read(byte[] buffer, int offset, int count) => throw new NotSupportedException();
        public override void Flush() => throw new NotSupportedException();
        public override long Seek(long offset, SeekOrigin origin) => throw new NotSupportedException();
        public override void SetLength(long value) => throw new NotSupportedException();
        public override void Write(byte[] buffer, int offset, int count) => throw new NotSupportedException();
    }
}
