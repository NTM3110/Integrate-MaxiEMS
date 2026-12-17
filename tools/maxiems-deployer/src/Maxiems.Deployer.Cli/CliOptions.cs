using System.Globalization;
using System.Net;
using Maxiems.Deployer.Core.Contracts;
using Maxiems.Deployer.Infrastructure.Deployment;

namespace Maxiems.Deployer.Cli;

public sealed record CliOptions(HostEndpoint Endpoint, string Username, string Payload,
    string Identity, string? Manifest, bool RequireReboot, DeploymentTargetProfile TargetProfile,
    bool KeepFailedReleaseForInspection, DeploymentKioskMode KioskMode, bool LocalBootstrap, DeploymentProfileMigration ProfileMigration = DeploymentProfileMigration.None,
    string? ManagementPasswordFile = null, bool InstallSway = false, bool InstallChromium = false, bool InstallBootLogos = false)
{
    public const string Usage = "maxiems-deployer deploy --host <host> [--port 22] --user <bootstrap-user> --payload <payload.zip> --identity <private-key> [--manifest <components.json>] [--deploy-option real|demo] [--migrate-profile demo-to-real|real-to-demo] [--kiosk managed|preserve|auto] [--install-sway] [--install-chromium] [--install-boot-logos] [--management-password-file <file>] [--require-reboot] [--keep-failed-release]\nmaxiems-deployer verify-payload <payload.zip>";

    public static CliOptions Parse(string[] args)
    {
        ArgumentNullException.ThrowIfNull(args);
        if (args.Length == 0 || args[0] != "deploy")
        {
            throw new ArgumentException(Usage);
        }
        var values = new Dictionary<string, string>(StringComparer.Ordinal);
        var reboot = false;
        var keepFailedRelease = false;
        var localBootstrap = false;
        var installSway = false;
        var installChromium = false;
        var installBootLogos = false;
        for (var index = 1; index < args.Length; index++)
        {
            var name = args[index];
            if (name == "-deploy-option")
            {
                name = "--deploy-option";
            }
            if (name == "--require-reboot" && !reboot)
            {
                reboot = true;
                continue;
            }
            if (name == "--keep-failed-release" && !keepFailedRelease)
            {
                keepFailedRelease = true;
                continue;
            }
            if (name == "--install-chromium" && !installChromium)
            {
                installChromium = true;
                continue;
            }
            if (name == "--install-sway" && !installSway)
            {
                installSway = true;
                continue;
            }
            if (name == "--install-boot-logos" && !installBootLogos)
            {
                installBootLogos = true;
                continue;
            }
            if (name == "--local-bootstrap" && !localBootstrap)
            {
                localBootstrap = true;
                continue;
            }
            if (name is not ("--host" or "--port" or "--user" or "--payload" or "--identity" or "--manifest" or "--deploy-option" or "--kiosk" or "--migrate-profile" or "--management-password-file")
                || index + 1 >= args.Length || args[index + 1].StartsWith("--", StringComparison.Ordinal)
                || !values.TryAdd(name, args[++index]))
            {
                throw new ArgumentException("Unknown, duplicate or incomplete option. " + Usage);
            }
        }
        string Required(string key) => values.TryGetValue(key, out var value) && !string.IsNullOrWhiteSpace(value)
            ? value : throw new ArgumentException("Missing required option: " + key);
        var host = Required("--host");
        if (Uri.CheckHostName(host) == UriHostNameType.Unknown)
        {
            throw new ArgumentException("Invalid host name or IP address.");
        }
        if (localBootstrap && !IsLoopbackLiteral(host))
        {
            throw new ArgumentException("Internal local bootstrap mode requires a loopback IP address.");
        }
        var port = 22;
        if (values.TryGetValue("--port", out var text) && (!int.TryParse(text, NumberStyles.None,
            CultureInfo.InvariantCulture, out port) || port is < 1 or > 65535))
        {
            throw new ArgumentException("SSH port must be between 1 and 65535.");
        }
        var targetProfile = values.GetValueOrDefault("--deploy-option") ?? "real";
        if (targetProfile is not ("real" or "demo"))
        {
            throw new ArgumentException("Deploy option must be real or demo.");
        }
        var migration = (values.GetValueOrDefault("--migrate-profile"), targetProfile) switch
        {
            (null, _) => DeploymentProfileMigration.None,
            ("demo-to-real", "real") => DeploymentProfileMigration.DemoToReal,
            ("real-to-demo", "demo") => DeploymentProfileMigration.RealToDemo,
            _ => throw new ArgumentException(
                "Use --deploy-option real with --migrate-profile demo-to-real, or --deploy-option demo with --migrate-profile real-to-demo."),
        };
        var kioskMode = values.GetValueOrDefault("--kiosk") ?? "managed";
        if (kioskMode is not ("managed" or "preserve" or "auto"))
        {
            throw new ArgumentException("Kiosk option must be managed, preserve or auto.");
        }
        return new(new(host, port), Required("--user"), Path.GetFullPath(Required("--payload")),
            Path.GetFullPath(Required("--identity")), values.TryGetValue("--manifest", out var manifest)
                ? Path.GetFullPath(manifest) : null, reboot,
            targetProfile == "demo" ? DeploymentTargetProfile.Demo : DeploymentTargetProfile.Real,
            keepFailedRelease, kioskMode switch
            {
                "preserve" => DeploymentKioskMode.Preserve,
                "auto" => DeploymentKioskMode.Auto,
                _ => DeploymentKioskMode.Managed,
            },
            localBootstrap, migration,
            values.TryGetValue("--management-password-file", out var passwordFile) ? Path.GetFullPath(passwordFile) : null, installSway, installChromium, installBootLogos);
    }

    internal static bool IsLoopbackLiteral(string host) =>
        IPAddress.TryParse(host, out var address) && IPAddress.IsLoopback(address);

    public static int ExitCode(DeploymentFinalState state) => state switch
    {
        DeploymentFinalState.Succeeded => 0,
        DeploymentFinalState.RolledBack => 3,
        DeploymentFinalState.Cancelled => 130,
        _ => 1,
    };
}
