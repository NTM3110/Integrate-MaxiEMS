using System.Collections.Immutable;
using System.IO.Compression;
using System.Text;

namespace Maxiems.Deployer.Infrastructure.Deployment;

public sealed record BootstrapPayloadAsset(string RemoteName, byte[] Content);

public static class BootstrapPayloadAssets
{
    private const string BootstrapHelperEntry = "remote/usr/local/libexec/maxiems-bootstrap-helper";
    private const string DeployHelperEntry = "remote/usr/local/libexec/maxiems-deploy-helper";
    private const string DeployOpsEntry = "remote/usr/local/libexec/maxiems-deploy-ops";
    private const string BmsSetupEntry = "remote/usr/local/libexec/maxiems-bms-setup";
    private const string SudoersEntry = "remote/etc/sudoers.d/maxiems-deployer";
    private const string KioskUnitEntry = "remote/etc/systemd/system/maxiems-kiosk.service";
    private const string KioskSwayEntry = "remote/etc/sway/maxiems-kiosk.conf";
    private const string KioskSupervisorEntry = "remote/usr/local/libexec/maxiems-kiosk-supervisor";
    private const string KioskGettyEntry =
        "remote/etc/systemd/system/getty@tty1.service.d/90-maxiems-kiosk-autologin.conf";
    private const string KioskProfileEntry = "remote/etc/profile.d/90-maxiems-kiosk-sway.sh";
    private const string KeyboardControllerEntry = "helpers/maxiems-keyboard-controller";
    private const string KeyboardBinaryEntry = "helpers/wvkbd-mobintl";
    private const string KeyboardHelperEntry = "remote/usr/local/sbin/maxiems-keyboard";
    private const string EdgeUnitEntry = "remote/etc/systemd/system/maxiems-edge.service";
    private const string JournalHelperEntry = "remote/usr/local/sbin/maxiems-journal-helper";
    private const string JournalLimitsEntry =
        "remote/etc/systemd/journald@maxiems-edge.conf.d/60-maxiems-limits.conf";

    private static readonly ImmutableArray<(string Entry, string RemoteName)> Required =
    [
        ("remote/usr/local/libexec/maxiems-bootstrap-helper", "maxiems-bootstrap-helper"),
        ("remote/usr/local/libexec/maxiems-deploy-helper", "maxiems-deploy-helper"),
        ("remote/usr/local/libexec/maxiems-deploy-ops", "maxiems-deploy-ops"),
        ("remote/usr/local/libexec/maxiems-helper-common", "maxiems-helper-common"),
        ("remote/usr/local/libexec/maxiems-edge-healthcheck", "maxiems-edge-healthcheck"),
        ("remote/usr/local/sbin/maxiems-network-helper", "maxiems-network-helper"),
        ("remote/usr/local/libexec/maxiems-network-ops", "maxiems-network-ops"),
        ("remote/usr/local/libexec/maxiems-prerequisite-ops", "maxiems-prerequisite-ops"),
        ("remote/usr/local/libexec/maxiems-runtime-config-ops", "maxiems-runtime-config-ops"),
        ("remote/usr/local/libexec/maxiems-kiosk-ops", "maxiems-kiosk-ops"),
        ("remote/usr/local/sbin/maxiems-time-helper", "maxiems-time-helper"),
        ("remote/usr/local/sbin/maxiems-journal-helper", "maxiems-journal-helper"),
        ("remote/usr/local/sbin/maxiems-system-helper", "maxiems-system-helper"),
        ("remote/usr/local/libexec/maxiems-bms-setup", "maxiems-bms-setup"),
        ("remote/usr/local/sbin/maxiems-wifi", "maxiems-wifi"),
        ("remote/usr/local/sbin/maxiems-netcfg", "maxiems-netcfg"),
        ("remote/usr/local/sbin/maxiems-gpio", "maxiems-gpio"),
        ("remote/usr/local/sbin/maxiems-keyboard", "maxiems-keyboard"),
        ("remote/etc/sudoers.d/maxiems-deployer", "maxiems-deployer.sudoers"),
        ("remote/etc/systemd/system/maxiems-edge.service", "maxiems-edge.service"),
        ("remote/etc/systemd/journald@maxiems-edge.conf.d/60-maxiems-limits.conf", "maxiems-journal-limits.conf"),
        ("remote/etc/systemd/system/maxiems-gpio-mode.service", "maxiems-gpio-mode.service"),
        ("remote/etc/nginx/sites-available/maxiems", "maxiems.nginx"),
    ];

    public static ImmutableArray<BootstrapPayloadAsset> Read(string payloadPath, string publicKey)
    {
        using var archive = ZipFile.OpenRead(payloadPath);
        var entries = archive.Entries.ToDictionary(entry => entry.FullName, StringComparer.Ordinal);
        ValidateDeploymentProfileProtocol(entries);
        var result = ImmutableArray.CreateBuilder<BootstrapPayloadAsset>(Required.Length + 1);
        foreach (var required in Required)
        {
            if (!entries.TryGetValue(required.Entry, out var entry))
            {
                throw new InvalidDataException($"Payload is missing bootstrap asset '{required.Entry}'.");
            }
            using var source = entry.Open();
            using var destination = new MemoryStream();
            source.CopyTo(destination);
            result.Add(new(required.RemoteName, destination.ToArray()));
        }
        foreach (var entry in archive.Entries.Where(entry =>
            entry.FullName.StartsWith("prerequisites/ubuntu-24.04/", StringComparison.Ordinal)
            && entry.FullName.EndsWith(".deb", StringComparison.Ordinal)))
        {
            var parts = entry.FullName.Split('/');
            if (parts.Length != 4 || (parts[2] != "amd64" && parts[2] != "arm64")
                || !System.Text.RegularExpressions.Regex.IsMatch(parts[3], @"^[A-Za-z0-9][A-Za-z0-9.+_:~%-]*\.deb$"))
                throw new InvalidDataException("Invalid offline package path.");
            using var source = entry.Open();
            using var destination = new MemoryStream();
            source.CopyTo(destination);
            var content = destination.ToArray();
            var name = parts[2] + "-" + parts[3];
            result.Add(new(name, content));
            result.Add(new(name + ".sha256", System.Text.Encoding.ASCII.GetBytes(
                Convert.ToHexString(System.Security.Cryptography.SHA256.HashData(content)).ToLowerInvariant())));
        }
        result.Add(new("maxiems-deploy.pub", System.Text.Encoding.UTF8.GetBytes(publicKey + "\n")));
        return result.ToImmutable();
    }

    public static void ValidateCompatibility(string payloadPath, bool installSway = false, bool installChromium = false,
        DeploymentProfileMigration profileMigration = DeploymentProfileMigration.None, bool installBootLogos = false)
    {
        using var archive = ZipFile.OpenRead(payloadPath);
        ValidateDeploymentProfileProtocol(
            archive.Entries.ToDictionary(entry => entry.FullName, StringComparer.Ordinal),
            installSway, installChromium, profileMigration, installBootLogos);
    }

    internal static bool SupportsKioskRefresh(string payloadPath)
    {
        using var archive = ZipFile.OpenRead(payloadPath);
        var entries = archive.Entries.ToDictionary(entry => entry.FullName, StringComparer.Ordinal);
        return ValidateKioskRefreshProtocol(ReadText(entries, SudoersEntry),
            ReadText(entries, DeployHelperEntry), ReadText(entries, DeployOpsEntry));
    }

    internal static bool SupportsModbusConfigRepair(string payloadPath)
    {
        using var archive = ZipFile.OpenRead(payloadPath);
        var entry = archive.GetEntry(DeployOpsEntry);
        if (entry is null)
            return false;
        using var reader = new StreamReader(entry.Open(), Encoding.UTF8, true);
        return ContainsExecutableLine(reader.ReadToEnd(), "repair_modbus_server_for_transaction");
    }

    private static bool ValidateKioskRefreshProtocol(string sudoers, string deployHelper, string deployOps)
    {
        const string command = "/usr/local/libexec/maxiems-deploy-helper kiosk-refresh";
        var rules = sudoers.Split('\n', StringSplitOptions.TrimEntries | StringSplitOptions.RemoveEmptyEntries)
            .Where(line => line.StartsWith(command, StringComparison.Ordinal))
            .Select(line => line.TrimEnd('\\').TrimEnd().TrimEnd(','))
            .ToArray();
        var dispatch = ContainsExecutableLine(deployHelper, "kiosk-refresh)");
        var operation = ContainsExecutableLine(deployOps,
            "kiosk-refresh) /usr/local/libexec/maxiems-kiosk-ops --refresh ;;");
        if (rules.Length == 0 && !dispatch && !operation)
            return false;
        if (rules is not [command] || !dispatch || !operation)
            throw new InvalidDataException("Payload has an incomplete kiosk refresh protocol; build a new full release.");
        return true;
    }

    private static void ValidateDeploymentProfileProtocol(
        Dictionary<string, ZipArchiveEntry> entries, bool installSway = false, bool installChromium = false,
        DeploymentProfileMigration profileMigration = DeploymentProfileMigration.None, bool installBootLogos = false)
    {
        var sudoers = ReadText(entries, SudoersEntry);
        var bootstrapHelper = ReadText(entries, BootstrapHelperEntry);
        var deployHelper = ReadText(entries, DeployHelperEntry);
        var deployOps = ReadText(entries, DeployOpsEntry);
        ValidateKioskRefreshProtocol(sudoers, deployHelper, deployOps);
        if (installBootLogos || ContainsExecutableLine(deployHelper, "install-boot-logos)"))
            ValidateBootLogoProtocol(entries, sudoers, deployHelper, deployOps);
        var bmsSetup = ReadText(entries, BmsSetupEntry);
        var kioskUnit = ReadText(entries, KioskUnitEntry);
        var kioskSway = ReadText(entries, KioskSwayEntry);
        const string wallpaperEntry = "remote/usr/share/maxiems/logoAT_1280x800.png";
        if (kioskSway.Contains("logoAT_1280x800.png", StringComparison.Ordinal)
            && (!entries.TryGetValue(wallpaperEntry, out var wallpaper) || wallpaper.Length == 0))
            throw new InvalidDataException($"Payload is missing kiosk background asset '{wallpaperEntry}'.");
        var kioskSupervisor = ReadText(entries, KioskSupervisorEntry);
        var kioskGetty = ReadText(entries, KioskGettyEntry);
        var kioskProfile = ReadText(entries, KioskProfileEntry);
        var keyboardController = ReadText(entries, KeyboardControllerEntry);
        var keyboardHelper = ReadText(entries, KeyboardHelperEntry);
        var edgeUnit = ReadText(entries, EdgeUnitEntry);
        var journalHelper = ReadText(entries, JournalHelperEntry);
        var journalLimits = ReadText(entries, JournalLimitsEntry);
        if (!entries.TryGetValue(KeyboardBinaryEntry, out var keyboardBinaryEntry))
            throw new InvalidDataException($"Payload is missing bootstrap asset '{KeyboardBinaryEntry}'.");
        using var keyboardBinaryStream = keyboardBinaryEntry.Open();
        Span<byte> keyboardHeader = stackalloc byte[20];
        if (keyboardBinaryStream.Read(keyboardHeader) != keyboardHeader.Length
            || !keyboardHeader[..6].SequenceEqual(new byte[] { 0x7f, (byte)'E', (byte)'L', (byte)'F', 2, 1 })
            || System.Buffers.Binary.BinaryPrimitives.ReadUInt16LittleEndian(keyboardHeader[18..20]) != 183)
            throw new InvalidDataException("Payload on-screen keyboard is not an AArch64 ELF64 binary.");
        var bmsSetupSudoCommands = sudoers
            .Split('\n', StringSplitOptions.TrimEntries | StringSplitOptions.RemoveEmptyEntries)
            .Where(line => line.StartsWith(
                "/usr/local/libexec/maxiems-deploy-helper bms-setup", StringComparison.Ordinal))
            .Select(line => line.TrimEnd('\\').TrimEnd().TrimEnd(','))
            .ToArray();
        var exactSudoers = bmsSetupSudoCommands.Length == 2
            && bmsSetupSudoCommands.Contains(
                "/usr/local/libexec/maxiems-deploy-helper bms-setup real", StringComparer.Ordinal)
            && bmsSetupSudoCommands.Contains(
                "/usr/local/libexec/maxiems-deploy-helper bms-setup demo", StringComparer.Ordinal);
        var migrationSudoCommands = sudoers.Split('\n', StringSplitOptions.TrimEntries | StringSplitOptions.RemoveEmptyEntries)
            .Where(line => line.StartsWith("/usr/local/libexec/maxiems-deploy-helper bms-migrate", StringComparison.Ordinal))
            .Select(line => line.TrimEnd('\\').TrimEnd().TrimEnd(',')).ToArray();
        const string forwardMigrationSudoCommand = "/usr/local/libexec/maxiems-deploy-helper bms-migrate-demo-to-real";
        const string reverseMigrationSudoCommand = "/usr/local/libexec/maxiems-deploy-helper bms-migrate-real-to-demo";
        var legacyMigration = migrationSudoCommands is [forwardMigrationSudoCommand]
            && ContainsExecutableLine(deployHelper, "bms-ready|bms-migrate-demo-to-real)")
            && ContainsExecutableLine(bmsSetup,
                "if os.geteuid() != 0 or (sys.argv[1:] not in (['setup', 'real'], ['setup', 'demo'], ['ready'], ['migrate-demo-to-real'])):");
        const string profileCommands =
            "['setup', 'real'], ['setup', 'demo'], ['ready'], ['migrate-demo-to-real'], ['migrate-real-to-demo']";
        var profileCommandGate = ContainsExecutableLine(bmsSetup, profileCommands + "):")
            || (ContainsExecutableLine(deployOps, "repair_modbus_server_for_transaction")
                && ContainsExecutableLine(bmsSetup, profileCommands + ",")
                && ContainsExecutableLine(bmsSetup, "['modbus-server-repair-needed'], ['repair-modbus-server']):"));
        var bidirectionalMigration = migrationSudoCommands.Length == 2
            && migrationSudoCommands.Contains(forwardMigrationSudoCommand, StringComparer.Ordinal)
            && migrationSudoCommands.Contains(reverseMigrationSudoCommand, StringComparer.Ordinal)
            && ContainsExecutableLine(deployHelper, "bms-ready|bms-migrate-demo-to-real|bms-migrate-real-to-demo)")
            && ContainsExecutableLine(deployOps,
                "bms-migrate-real-to-demo) /usr/local/libexec/maxiems-bms-setup migrate-real-to-demo ;;")
            && ContainsExecutableLine(bmsSetup,
                "if os.geteuid() != 0 or sys.argv[1:] not in (")
            && profileCommandGate;
        var diagnosticsSudoers = sudoers
            .Split('\n', StringSplitOptions.TrimEntries | StringSplitOptions.RemoveEmptyEntries)
            .Select(line => line.TrimEnd('\\').TrimEnd().TrimEnd(','))
            .Contains(
                "/usr/local/libexec/maxiems-deploy-helper diagnostics",
                StringComparer.Ordinal);
        var kioskSudoCommands = sudoers
            .Split('\n', StringSplitOptions.TrimEntries | StringSplitOptions.RemoveEmptyEntries)
            .Where(line => line.StartsWith(
                "/usr/local/libexec/maxiems-deploy-helper runtime-config", StringComparison.Ordinal))
            .Select(line => line.TrimEnd('\\').TrimEnd().TrimEnd(','))
            .ToArray();
        var kioskSudoers = kioskSudoCommands.Length == 2
            && kioskSudoCommands.Contains(
                "/usr/local/libexec/maxiems-deploy-helper runtime-config managed", StringComparer.Ordinal)
            && kioskSudoCommands.Contains(
                "/usr/local/libexec/maxiems-deploy-helper runtime-config preserve", StringComparer.Ordinal);
        var keyboardSudoCommands = sudoers
            .Split('\n', StringSplitOptions.TrimEntries | StringSplitOptions.RemoveEmptyEntries)
            .Where(line => line.StartsWith(
                "/usr/local/sbin/maxiems-keyboard", StringComparison.Ordinal))
            .Select(line => line.TrimEnd('\\').TrimEnd().TrimEnd(','))
            .ToArray();
        var keyboardSudoers = keyboardSudoCommands.Length == 4
            && keyboardSudoCommands.Contains(
                "/usr/local/sbin/maxiems-keyboard normal", StringComparer.Ordinal)
            && keyboardSudoCommands.Contains(
                "/usr/local/sbin/maxiems-keyboard dialer", StringComparer.Ordinal)
            && keyboardSudoCommands.Contains(
                "/usr/local/sbin/maxiems-keyboard hide", StringComparer.Ordinal)
            && keyboardSudoCommands.Contains(
                "/usr/local/sbin/maxiems-keyboard force-normal", StringComparer.Ordinal);

        if (installSway && (!ContainsExecutableLine(deployHelper, "install-prerequisites|install-sway|install-chromium)")
            || !ContainsExecutableLine(deployOps,
                "install-sway) /usr/local/libexec/maxiems-prerequisite-ops --install-sway ;;")
            || !sudoers.Split('\n', StringSplitOptions.TrimEntries | StringSplitOptions.RemoveEmptyEntries)
                .Select(line => line.TrimEnd('\\').TrimEnd().TrimEnd(','))
                .Contains("/usr/local/libexec/maxiems-deploy-helper install-sway", StringComparer.Ordinal)))
            throw new InvalidDataException("Payload does not support --install-sway; build a new full release.");

        if (installChromium)
        {
            if (!ContainsExecutableLine(deployHelper, "install-prerequisites|install-sway|install-chromium)")
                || !ContainsExecutableLine(deployOps,
                    "install-chromium) /usr/local/libexec/maxiems-prerequisite-ops --install-chromium ;;")
                || !sudoers.Split('\n', StringSplitOptions.TrimEntries | StringSplitOptions.RemoveEmptyEntries)
                    .Select(line => line.TrimEnd('\\').TrimEnd().TrimEnd(','))
                    .Contains("/usr/local/libexec/maxiems-deploy-helper install-chromium", StringComparer.Ordinal))
                throw new InvalidDataException("Payload does not support --install-chromium; build a new full release.");

        }

        if (installSway)
        {
            string[] packages = ["sway", "swaybg", "xwayland", "dbus-user-session", "fonts-dejavu-core"];
            var packageEntries = entries.Keys.Where(path =>
                path.StartsWith("prerequisites/ubuntu-24.04/", StringComparison.Ordinal)
                && path.EndsWith(".deb", StringComparison.Ordinal)).Select(path => path.Split('/'))
                .Where(parts => parts.Length == 4).GroupBy(parts => parts[2]).ToArray();
            if (packageEntries.Length == 0 || packageEntries.Any(architecture =>
                !packages.All(package => architecture.Any(parts =>
                    parts[3].StartsWith(package + "_", StringComparison.Ordinal)))))
                throw new InvalidDataException("Payload is missing offline Sway packages; rebuild the complete offline dependency closure.");
        }

        var compatible = exactSudoers
            && ContainsExecutableLine(bootstrapHelper, "if [[ \"$#\" == 1 && \"$1\" == inspect-installed ]]; then")
            && ContainsExecutableLine(bootstrapHelper, "inspect_installed")
            && sudoers.Contains("/usr/local/libexec/maxiems-deploy-helper bootstrap-admin-password *", StringComparison.Ordinal)
            && ContainsExecutableLine(deployHelper, "bootstrap-config|bootstrap-admin-password)")
            && ContainsExecutableLine(deployOps, "bootstrap-admin-password) install_bootstrap_config \"$2\" \"$3\" true ;;")
            && diagnosticsSudoers
            && ContainsExecutableLine(edgeUnit, "LogNamespace=maxiems-edge")
            && journalHelper.Contains("systemd-journald@maxiems-edge.service", StringComparison.Ordinal)
            && journalHelper.Contains("Expected seven integer journal limits", StringComparison.Ordinal)
            && sudoers.Contains("/usr/local/sbin/maxiems-journal-helper status", StringComparison.Ordinal)
            && sudoers.Contains("/usr/local/sbin/maxiems-journal-helper configure *", StringComparison.Ordinal)
            && ContainsExecutableLine(journalLimits, "SystemMaxUse=128M")
            && ContainsExecutableLine(journalLimits, "SystemKeepFree=1024M")
            && kioskSudoers
            && ContainsExecutableLine(deployHelper, "require_arg_count 2 \"$#\"")
            && ContainsExecutableLine(deployHelper,
                "[[ \"$2\" == 'managed' || \"$2\" == 'preserve' ]] || die 'invalid kiosk mode'")
            && ContainsExecutableLine(deployHelper,
                "[[ \"$2\" == 'real' || \"$2\" == 'demo' ]] || die 'invalid BMS deployment profile'")
            && (bidirectionalMigration || legacyMigration)
            && ContainsExecutableLine(deployOps,
                "bms-migrate-demo-to-real) /usr/local/libexec/maxiems-bms-setup migrate-demo-to-real ;;")
            && ContainsExecutableLine(deployHelper, "status|diagnostics)")
            && ContainsExecutableLine(deployOps,
                "bms-setup) /usr/local/libexec/maxiems-bms-setup setup \"$2\" ;;")
            && ContainsExecutableLine(deployOps, "if [[ \"$2\" == 'managed' ]]; then")
            && ContainsExecutableLine(deployOps, "diagnostics)")
            && ContainsExecutableLine(kioskUnit, "User=admin")
            && ContainsExecutableLine(kioskUnit, "Group=admin")
            && !ContainsExecutableLine(kioskUnit, "User=root")
            && !ContainsExecutableLine(kioskUnit, "Group=root")
            && !kioskUnit.Contains("NoNewPrivileges=", StringComparison.Ordinal)
            && ContainsExecutableLine(kioskUnit, "WantedBy=multi-user.target")
            && kioskUnit.Contains("maxiems-kiosk-supervisor", StringComparison.Ordinal)
            && kioskSway.Contains("maxiems-keyboard-controller", StringComparison.Ordinal)
            && ContainsExecutableLine(kioskSway, "output DSI-1 transform 270")
            && ContainsExecutableLine(kioskSway,
                "calibration_matrix 0 -1 1 1 0 0")
            && !kioskSway.Contains("maxiems-kiosk-session-start", StringComparison.Ordinal)
            && kioskSupervisor.Contains("http://localhost:80", StringComparison.Ordinal)
            && kioskSupervisor.Contains("WAYLAND_DISPLAY", StringComparison.Ordinal)
            && kioskSupervisor.Contains("stat.S_ISSOCK", StringComparison.Ordinal)
            && ContainsExecutableLine(kioskGetty, "ExecStart=")
            && ContainsExecutableLine(kioskGetty,
                "ExecStart=-/sbin/agetty --autologin admin --noclear %I $TERM")
            && ContainsExecutableLine(kioskProfile,
                "if [ \"$(/usr/bin/id -un)\" = admin ] && \\")
            && ContainsExecutableLine(kioskProfile,
                "[ -z \"${SSH_CONNECTION:-}\" ] && \\")
            && ContainsExecutableLine(kioskProfile,
                "[ -z \"${SSH_TTY:-}\" ] && \\")
            && ContainsExecutableLine(kioskProfile,
                "[ \"$maxiems_kiosk_tty\" = /dev/tty1 ]; then")
            && ContainsExecutableLine(kioskProfile, "unset WAYLAND_DISPLAY DISPLAY")
            && ContainsExecutableLine(kioskProfile, "exec /usr/bin/sway");
        compatible = compatible
            && keyboardController.Contains("/var/lib/maxiems/kbd/kbd-command", StringComparison.Ordinal)
            && keyboardController.Contains("helpers/wvkbd-mobintl", StringComparison.Ordinal)
            && ContainsExecutableLine(keyboardController, "stop_keyboard() {")
            && ContainsExecutableLine(keyboardController, "if stop_keyboard; then")
            && ContainsExecutableLine(keyboardController,
                "kill -KILL -- \"${pids[@]}\" 2>/dev/null || true")
            && ContainsExecutableLine(keyboardController,
                "\"$keyboard\" --non-exclusive &")
            && ContainsExecutableLine(keyboardController,
                "\"$keyboard\" --non-exclusive -l dialer &")
            && keyboardHelper.Contains("normal|dialer|hide", StringComparison.Ordinal)
            && keyboardSudoers;

        if (!compatible)
        {
            throw new InvalidDataException(
                "Payload bootstrap protocol does not support the required deployment profile, kiosk mode, and failure diagnostics; build a new full release. A CLI-only build is insufficient.");
        }
        if (profileMigration == DeploymentProfileMigration.RealToDemo && !bidirectionalMigration)
        {
            throw new InvalidDataException(
                "Payload bootstrap protocol does not support real-to-demo migration. Build a new full release containing the updated helpers.");
        }
    }

    private static void ValidateBootLogoProtocol(Dictionary<string, ZipArchiveEntry> entries,
        string sudoers, string deployHelper, string deployOps)
    {
        const string command = "/usr/local/libexec/maxiems-deploy-helper install-boot-logos";
        var rules = sudoers.Split('\n', StringSplitOptions.TrimEntries | StringSplitOptions.RemoveEmptyEntries)
            .Where(line => line.StartsWith(command, StringComparison.Ordinal))
            .Select(line => line.TrimEnd('\\').TrimEnd().TrimEnd(','))
            .ToArray();
        if (rules is not [command] || !ContainsExecutableLine(deployHelper, "install-boot-logos)")
            || !ContainsExecutableLine(deployOps, "install-boot-logos) install_boot_logos ;;"))
            throw new InvalidDataException("Payload does not support --install-boot-logos; build a new full release.");

        foreach (var name in new[] { "logo.bmp", "logo_kernel.bmp" })
        {
            if (!entries.TryGetValue("boot-logos/" + name, out var entry) || entry.Length < 14)
                throw new InvalidDataException($"Payload is missing boot logo '{name}'.");
            using var stream = entry.Open();
            if (stream.ReadByte() != 'B' || stream.ReadByte() != 'M')
                throw new InvalidDataException($"Payload boot logo '{name}' must be a BMP file.");
        }
    }

    private static bool ContainsExecutableLine(string source, string expected)
    {
        return source
            .Split('\n', StringSplitOptions.TrimEntries | StringSplitOptions.RemoveEmptyEntries)
            .Any(line => !line.StartsWith('#') && line.Equals(expected, StringComparison.Ordinal));
    }

    private static string ReadText(
        Dictionary<string, ZipArchiveEntry> entries,
        string path)
    {
        if (!entries.TryGetValue(path, out var entry))
        {
            throw new InvalidDataException($"Payload is missing bootstrap asset '{path}'.");
        }
        using var reader = new StreamReader(entry.Open(), Encoding.UTF8, true);
        return reader.ReadToEnd();
    }
}
