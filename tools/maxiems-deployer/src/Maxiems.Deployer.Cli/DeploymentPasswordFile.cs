using System.Runtime.Versioning;
using Maxiems.Deployer.Infrastructure.Deployment;

namespace Maxiems.Deployer.Cli;

public static class DeploymentPasswordFile
{
    public const string FileName = "openems-management-password.txt";

    [SupportedOSPlatform("linux")]
    public static OpenEmsManagementPasswordMode Validate(CliOptions options, ReadOnlySpan<char> entered)
    {
        var path = options.ManagementPasswordFile ?? Path.Combine(Path.GetDirectoryName(options.Payload)!, FileName);
        var file = new FileInfo(path);
        if (!file.Exists && file.LinkTarget is null && options.ManagementPasswordFile is null)
        {
            return OpenEmsManagementPasswordMode.VerifyExisting;
        }
        if (!file.Exists || file.LinkTarget is not null || file.Length is < 1 or > 4096)
        {
            throw new ArgumentException("Management password file must be a regular nonempty file of at most 4096 bytes.");
        }
        var mode = File.GetUnixFileMode(path);
        if ((mode & ~(UnixFileMode.UserRead | UnixFileMode.UserWrite)) != 0 || (mode & UnixFileMode.UserRead) == 0)
        {
            throw new ArgumentException("Management password file must have private permissions; use chmod 600.");
        }
        var expected = File.ReadAllText(path).TrimEnd('\r', '\n').ToCharArray();
        try
        {
            if (expected.Length == 0 || expected.Contains('\r') || expected.Contains('\n') || expected.Contains('\0'))
            {
                throw new ArgumentException("Management password file must contain exactly one nonempty password line.");
            }
            foreach (var forbidden in new[] { "admin", "installer", "owner", "user" })
            {
                if (expected.AsSpan().SequenceEqual(forbidden))
                {
                    throw new ArgumentException("A repository default OpenEMS password is forbidden.");
                }
            }
            var different = expected.Length ^ entered.Length;
            for (var index = 0; index < Math.Min(expected.Length, entered.Length); index++)
            {
                different |= expected[index] ^ entered[index];
            }
            if (different != 0)
            {
                throw new ArgumentException("OpenEMS management password does not match the deploy-folder password. Deployment has not started.");
            }
            return OpenEmsManagementPasswordMode.ResetAdministrator;
        }
        finally
        {
            Array.Clear(expected);
        }
    }
}
