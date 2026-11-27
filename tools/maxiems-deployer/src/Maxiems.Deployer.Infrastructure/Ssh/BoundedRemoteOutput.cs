using System.Text;

namespace Maxiems.Deployer.Infrastructure.Ssh;

// Drains even newline-free output with bounded memory; oversized lines cannot become protocol records.
internal static class BoundedRemoteOutput
{
    internal const int CaptureLimit = 32768;
    internal const int LineLimit = 160;
    internal const string Prefix = "MAXIEMS_PROGRESS_V1|";

    internal static async Task<string> ReadAsync(Stream stream, Action<string>? progress,
        CancellationToken cancellationToken)
    {
        using var reader = new StreamReader(stream, Encoding.UTF8, false, 4096, leaveOpen: true);
        var buffer = new char[4096];
        var capture = new StringBuilder(CaptureLimit);
        var line = new StringBuilder(LineLimit);
        var oversized = false;
        while (true)
        {
            var length = await reader.ReadAsync(buffer.AsMemory(), cancellationToken).ConfigureAwait(false);
            if (length == 0)
            {
                break;
            }
            capture.Append(buffer, 0, length);
            if (capture.Length > CaptureLimit)
            {
                capture.Remove(0, capture.Length - CaptureLimit);
            }
            if (progress is null)
            {
                continue;
            }
            for (var i = 0; i < length; i++)
            {
                var character = buffer[i];
                if (character == '\n')
                {
                    if (!oversized && line.ToString().StartsWith(Prefix, StringComparison.Ordinal))
                    {
                        progress(line.ToString());
                    }
                    line.Clear();
                    oversized = false;
                }
                else if (line.Length < LineLimit)
                {
                    line.Append(character);
                }
                else
                {
                    oversized = true;
                }
            }
        }
        return capture.ToString();
    }
}
