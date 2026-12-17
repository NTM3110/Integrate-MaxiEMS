using System.IO.Compression;
using Maxiems.Deployer.Infrastructure.Deployment;
using Microsoft.VisualStudio.TestTools.UnitTesting;

namespace Maxiems.Deployer.Infrastructure.Tests.Deployment;

[TestClass]
public sealed class BootstrapPayloadAssetsTests
{
    [TestMethod]
    [DataRow("repair_modbus_server_for_transaction", true)]
    [DataRow("# repair_modbus_server_for_transaction", false)]
    public void SameReleaseUsesTransactionWhenBundledRuntimeRepairsModbusConfig(string command, bool expected)
    {
        using var payload = CreatePayload(ProfileAwareSudoers);
        Assert.IsFalse(BootstrapPayloadAssets.SupportsModbusConfigRepair(payload.Path));
        const string helper = "remote/usr/local/libexec/maxiems-deploy-ops";
        using (var archive = ZipFile.Open(payload.Path, ZipArchiveMode.Update))
        {
            archive.GetEntry(helper)!.Delete();
            using var writer = new StreamWriter(archive.CreateEntry(helper).Open());
            writer.WriteLine(command);
        }
        var supported = BootstrapPayloadAssets.SupportsModbusConfigRepair(payload.Path);
        Assert.AreEqual(expected, supported);
        Assert.AreEqual(expected, DeploymentEngine.RequiresReleaseTransaction(redeploy: true, quiesceLegacy: false,
            repairModbusConfig: supported));
    }

    [TestMethod]
    public void ProfileProtocolAcceptsBothInternalModbusRepairCommandsWithInstallerHook()
    {
        const string reverse = "/usr/local/libexec/maxiems-deploy-helper bms-migrate-real-to-demo\n";
        using var payload = CreatePayload(ProfileAwareSudoers + reverse, supportRealToDemo: true,
            supportModbusConfigRepair: true);
        BootstrapPayloadAssets.ValidateCompatibility(payload.Path, profileMigration: DeploymentProfileMigration.RealToDemo);
        Assert.IsTrue(BootstrapPayloadAssets.SupportsModbusConfigRepair(payload.Path));
    }

    [TestMethod]
    public void BootLogoInstallationRequiresBothBmpAssetsAndExactPermission()
    {
        using var older = CreatePayload(ProfileAwareSudoers);
        BootstrapPayloadAssets.ValidateCompatibility(older.Path);
        Assert.Throws<InvalidDataException>(
            () => BootstrapPayloadAssets.ValidateCompatibility(older.Path, installBootLogos: true));

        const string rule = "/usr/local/libexec/maxiems-deploy-helper install-boot-logos";
        using var complete = CreatePayload(ProfileAwareSudoers + rule + ",\n", supportBootLogos: true);
        BootstrapPayloadAssets.ValidateCompatibility(complete.Path, installBootLogos: true);
        using (var archive = ZipFile.Open(complete.Path, ZipArchiveMode.Update))
            archive.GetEntry("boot-logos/logo_kernel.bmp")!.Delete();
        Assert.Throws<InvalidDataException>(
            () => BootstrapPayloadAssets.ValidateCompatibility(complete.Path, installBootLogos: true));

        using var wildcard = CreatePayload(ProfileAwareSudoers + rule + " *,\n", supportBootLogos: true);
        Assert.Throws<InvalidDataException>(
            () => BootstrapPayloadAssets.ValidateCompatibility(wildcard.Path, installBootLogos: true));
    }

    [TestMethod]
    public void PayloadWithoutLocalReadOnlyInspectionVerbIsRejectedBeforeTargetConnection()
    {
        using var payload = CreatePayload(ProfileAwareSudoers, bootstrapHelper: "install-layout only");
        Assert.Throws<InvalidDataException>(() => BootstrapPayloadAssets.ValidateCompatibility(payload.Path));
    }

    [TestMethod]
    public void WildcardProfileMigrationIsRejected()
    {
        using var payload = CreatePayload(ProfileAwareSudoers + "/usr/local/libexec/maxiems-deploy-helper bms-migrate-demo-to-real *\n");
        Assert.Throws<InvalidDataException>(() => BootstrapPayloadAssets.ValidateCompatibility(payload.Path));
    }

    [TestMethod]
    public void ForwardOnlyReleaseRemainsCompatibleWithDemoToReal()
    {
        using var payload = CreatePayload(ProfileAwareSudoers);
        BootstrapPayloadAssets.ValidateCompatibility(payload.Path, profileMigration: DeploymentProfileMigration.DemoToReal);
        var error = Assert.Throws<InvalidDataException>(() => BootstrapPayloadAssets.ValidateCompatibility(payload.Path,
            profileMigration: DeploymentProfileMigration.RealToDemo));
        StringAssert.Contains(error.Message, "does not support real-to-demo migration");
    }

    [TestMethod]
    public void RealToDemoRequiresExactPermissionsAndHelperSupport()
    {
        const string reverseSudoers = "/usr/local/libexec/maxiems-deploy-helper bms-migrate-real-to-demo";
        using var complete = CreatePayload(ProfileAwareSudoers + reverseSudoers + "\n", supportRealToDemo: true);
        BootstrapPayloadAssets.ValidateCompatibility(complete.Path, profileMigration: DeploymentProfileMigration.RealToDemo);
        BootstrapPayloadAssets.ValidateCompatibility(complete.Path, profileMigration: DeploymentProfileMigration.DemoToReal);

        using var forwardOnlyHelpers = CreatePayload(ProfileAwareSudoers + reverseSudoers + "\n");
        Assert.Throws<InvalidDataException>(() => BootstrapPayloadAssets.ValidateCompatibility(forwardOnlyHelpers.Path,
            profileMigration: DeploymentProfileMigration.RealToDemo));

        using var wildcard = CreatePayload(ProfileAwareSudoers + reverseSudoers + " *\n", supportRealToDemo: true);
        Assert.Throws<InvalidDataException>(() => BootstrapPayloadAssets.ValidateCompatibility(wildcard.Path,
            profileMigration: DeploymentProfileMigration.RealToDemo));
    }

    [TestMethod]
    public void PayloadWithoutExplicitProfileMigrationProtocolIsRejected()
    {
        using var payload = CreatePayload(ProfileAwareSudoers.Replace(
            "/usr/local/libexec/maxiems-deploy-helper bms-migrate-demo-to-real", "missing-migration", StringComparison.Ordinal));
        Assert.Throws<InvalidDataException>(() => BootstrapPayloadAssets.ValidateCompatibility(payload.Path));
    }

    [TestMethod]
    public void AutoKioskRequiresBothCapabilitiesEvenWhenRawFlagsAreFalse()
    {
        using var legacy = CreatePayload(ProfileAwareSudoers);
        BootstrapPayloadAssets.ValidateCompatibility(legacy.Path);
        var request = new DeploymentExecutionRequest(new("127.0.0.1", 22), "admin", default,
            "key", default, default, legacy.Path, null, false, "reports")
        { KioskMode = DeploymentKioskMode.Auto };
        Assert.IsFalse(request.InstallSway);
        Assert.IsFalse(request.InstallChromium);
        Assert.Throws<InvalidDataException>(() => BootstrapPayloadAssets.ValidateCompatibility(
            legacy.Path, request.EffectiveInstallSway, request.EffectiveInstallChromium));
        using var complete = CreatePayload(ProfileAwareSudoers +
            "/usr/local/libexec/maxiems-deploy-helper install-sway,\n" +
            "/usr/local/libexec/maxiems-deploy-helper install-chromium,\n", supportSway: true, supportChromium: true);
        BootstrapPayloadAssets.ValidateCompatibility(complete.Path,
            request.EffectiveInstallSway, request.EffectiveInstallChromium);
    }

    [TestMethod]
    public void OptionalChromiumRequiresExplicitProtocolWithoutOfflineBrowserPackages()
    {
        using var legacy = CreatePayload(ProfileAwareSudoers);
        Assert.Throws<InvalidDataException>(() =>
            BootstrapPayloadAssets.ValidateCompatibility(legacy.Path, installChromium: true));
        using var complete = CreatePayload(ProfileAwareSudoers +
            "/usr/local/libexec/maxiems-deploy-helper install-chromium,\n", supportChromium: true);
        BootstrapPayloadAssets.ValidateCompatibility(complete.Path, installChromium: true);
    }

    [TestMethod]
    public void OptionalSwayRequiresNewHelperProtocolAndOfflinePackages()
    {
        using var legacy = CreatePayload(ProfileAwareSudoers);
        Assert.Throws<InvalidDataException>(() => BootstrapPayloadAssets.ValidateCompatibility(legacy.Path, installSway: true));
        using var complete = CreatePayload(ProfileAwareSudoers +
            "/usr/local/libexec/maxiems-deploy-helper install-sway,\n", supportSway: true);
        BootstrapPayloadAssets.ValidateCompatibility(complete.Path, installSway: true);
        using (var archive = ZipFile.Open(complete.Path, ZipArchiveMode.Update))
            archive.GetEntry("prerequisites/ubuntu-24.04/arm64/xwayland_1_arm64.deb")!.Delete();
        Assert.Throws<InvalidDataException>(() => BootstrapPayloadAssets.ValidateCompatibility(complete.Path, installSway: true));
    }

    [TestMethod]
    public void OptionalSwayRejectsMissingWallpaperRenderer()
    {
        using var complete = CreatePayload(ProfileAwareSudoers +
            "/usr/local/libexec/maxiems-deploy-helper install-sway,\n", supportSway: true);
        using (var archive = ZipFile.Open(complete.Path, ZipArchiveMode.Update))
            archive.GetEntry("prerequisites/ubuntu-24.04/arm64/swaybg_1_arm64.deb")!.Delete();
        // Legacy payloads without opt-in are still accepted.
        BootstrapPayloadAssets.ValidateCompatibility(complete.Path);
        Assert.Throws<InvalidDataException>(() => BootstrapPayloadAssets.ValidateCompatibility(complete.Path, installSway: true));
    }

    [TestMethod]
    public void ReferencedWallpaperMustExistBeforeTargetConnection()
    {
        using var payload = CreatePayload(ProfileAwareSudoers);
        using (var archive = ZipFile.Open(payload.Path, ZipArchiveMode.Update))
        {
            var entry = archive.GetEntry("remote/etc/sway/maxiems-kiosk.conf")!;
            using var reader = new StreamReader(entry.Open());
            var sway = reader.ReadToEnd();
            reader.Dispose();
            entry.Delete();
            using var writer = new StreamWriter(archive.CreateEntry("remote/etc/sway/maxiems-kiosk.conf").Open());
            writer.Write(sway + "\noutput * bg /opt/maxiems/current/remote/usr/share/maxiems/logoAT_1280x800.png fit #ffffff\n");
        }
        Assert.Throws<InvalidDataException>(() => BootstrapPayloadAssets.ValidateCompatibility(payload.Path));
        using (var archive = ZipFile.Open(payload.Path, ZipArchiveMode.Update))
        using (var stream = archive.CreateEntry("remote/usr/share/maxiems/logoAT_1280x800.png").Open())
            stream.Write(new byte[] { 137, 80, 78, 71 });
        BootstrapPayloadAssets.ValidateCompatibility(payload.Path);
    }

    [TestMethod]
    public void ProfileAwareBootstrapProtocolIsAccepted()
    {
        using var payload = CreatePayload(ProfileAwareSudoers);
        BootstrapPayloadAssets.ValidateCompatibility(payload.Path);
    }

    [TestMethod]
    public void PayloadWithoutKioskModeProtocolIsRejectedBeforeTargetMutation()
    {
        using var payload = CreatePayload(ProfileAwareSudoers.Replace(
            "/usr/local/libexec/maxiems-deploy-helper runtime-config preserve, \\\n",
            string.Empty, StringComparison.Ordinal));

        var exception = Assert.Throws<InvalidDataException>(
            () => BootstrapPayloadAssets.ValidateCompatibility(payload.Path));
        StringAssert.Contains(exception.Message, "kiosk mode");
    }

    [TestMethod]
    public void ArgumentlessBmsSetupSudoersIsRejectedBeforeTargetMutation()
    {
        using var payload = CreatePayload(
            "/usr/local/libexec/maxiems-deploy-helper bms-setup, \\\n");

        var exception = Assert.Throws<InvalidDataException>(
            () => BootstrapPayloadAssets.ValidateCompatibility(payload.Path));

        StringAssert.Contains(exception.Message, "build a new full release");
        StringAssert.Contains(exception.Message, "CLI-only build is insufficient");
    }

    [TestMethod]
    public void WildcardBmsSetupSudoersIsRejected()
    {
        using var payload = CreatePayload(
            ProfileAwareSudoers + "/usr/local/libexec/maxiems-deploy-helper bms-setup *\n");

        Assert.Throws<InvalidDataException>(
            () => BootstrapPayloadAssets.ValidateCompatibility(payload.Path));
    }

    [TestMethod]
    public void ProtocolSnippetsInCommentsDoNotBypassCompatibilityGate()
    {
        using var payload = CreatePayload(ProfileAwareSudoers,
            deployHelper: """
                # require_arg_count 2 "$#"
                # [[ "$2" == 'real' || "$2" == 'demo' ]] || die 'invalid BMS deployment profile'
                """);

        var exception = Assert.Throws<InvalidDataException>(
            () => BootstrapPayloadAssets.ValidateCompatibility(payload.Path));

        StringAssert.Contains(exception.Message, "build a new full release");
    }

    [TestMethod]
    public void PayloadWithoutFailureDiagnosticsProtocolIsRejected()
    {
        using var payload = CreatePayload(
            ProfileAwareSudoers.Replace(
                "/usr/local/libexec/maxiems-deploy-helper diagnostics, \\\n",
                string.Empty,
                StringComparison.Ordinal));

        var exception = Assert.Throws<InvalidDataException>(
            () => BootstrapPayloadAssets.ValidateCompatibility(payload.Path));

        StringAssert.Contains(exception.Message, "failure diagnostics");
        StringAssert.Contains(exception.Message, "new full release");
    }

    [TestMethod]
    public void PayloadWithoutChromiumKioskAssetsIsRejectedBeforeTargetMutation()
    {
        using var payload = CreatePayload(ProfileAwareSudoers, includeKiosk: false);

        var exception = Assert.Throws<InvalidDataException>(
            () => BootstrapPayloadAssets.ValidateCompatibility(payload.Path));

        StringAssert.Contains(exception.Message, "maxiems-kiosk.service");
    }

    [TestMethod]
    public void PayloadWithRootKioskSystemServiceIsRejectedBeforeTargetMutation()
    {
        using var payload = CreatePayload(ProfileAwareSudoers, kioskUnit: """
            User=root
            ExecStart=/usr/bin/python3 /opt/maxiems/current/remote/usr/local/libexec/maxiems-kiosk-supervisor
            WantedBy=multi-user.target
            """);

        var exception = Assert.Throws<InvalidDataException>(
            () => BootstrapPayloadAssets.ValidateCompatibility(payload.Path));

        StringAssert.Contains(exception.Message, "new full release");
    }

    [TestMethod]
    public void PayloadWithRootKioskSystemServiceGroupIsRejectedBeforeTargetMutation()
    {
        using var payload = CreatePayload(ProfileAwareSudoers, kioskUnit: """
            User=admin
            Group=root
            ExecStart=/usr/bin/python3 /opt/maxiems/current/remote/usr/local/libexec/maxiems-kiosk-supervisor
            WantedBy=multi-user.target
            """);

        var exception = Assert.Throws<InvalidDataException>(
            () => BootstrapPayloadAssets.ValidateCompatibility(payload.Path));

        StringAssert.Contains(exception.Message, "new full release");
    }

    [TestMethod]
    public void PayloadThatBlocksSnapChromiumPrivilegeTransitionIsRejectedBeforeTargetMutation()
    {
        using var payload = CreatePayload(ProfileAwareSudoers, kioskUnit: """
            User=admin
            Group=admin
            ExecStart=/usr/bin/python3 /opt/maxiems/current/remote/usr/local/libexec/maxiems-kiosk-supervisor
            NoNewPrivileges=true
            WantedBy=multi-user.target
            """);

        var exception = Assert.Throws<InvalidDataException>(
            () => BootstrapPayloadAssets.ValidateCompatibility(payload.Path));

        StringAssert.Contains(exception.Message, "new full release");
    }

    [TestMethod]
    public void CommentOnlySshGuardDoesNotSatisfyKioskProfileContract()
    {
        using var payload = CreatePayload(ProfileAwareSudoers, kioskProfile: """
            # if [ "$(/usr/bin/id -un)" = admin ] && \
            # [ -z "${SSH_CONNECTION:-}" ] && \
            # [ -z "${SSH_TTY:-}" ] && \
            # [ "$maxiems_kiosk_tty" = /dev/tty1 ] && \
            # [ -z "${WAYLAND_DISPLAY:-}" ] && \
            # [ -z "${DISPLAY:-}" ]; then
            exec /usr/bin/sway
            """);

        Assert.Throws<InvalidDataException>(
            () => BootstrapPayloadAssets.ValidateCompatibility(payload.Path));
    }

    [TestMethod]
    public void ReversedDsiPanelTransformIsRejectedBeforeTargetMutation()
    {
        using var payload = CreatePayload(ProfileAwareSudoers,
            kioskSway: "output DSI-1 transform 90\n" +
            "input type:touch {\ncalibration_matrix 0 -1 1 1 0 0\n}\n" +
            "exec /opt/maxiems/current/helpers/maxiems-keyboard-controller\n");

        Assert.Throws<InvalidDataException>(
            () => BootstrapPayloadAssets.ValidateCompatibility(payload.Path));
    }

    [TestMethod]
    public void MissingTouchCalibrationForRotatedPanelIsRejectedBeforeTargetMutation()
    {
        using var payload = CreatePayload(ProfileAwareSudoers,
            kioskSway: "output DSI-1 transform 270\n" +
            "exec /opt/maxiems/current/helpers/maxiems-keyboard-controller\n");

        Assert.Throws<InvalidDataException>(
            () => BootstrapPayloadAssets.ValidateCompatibility(payload.Path));
    }

    [TestMethod]
    public void ExclusiveKeyboardThatResizesChromiumIsRejectedBeforeTargetMutation()
    {
        using var payload = CreatePayload(ProfileAwareSudoers,
            keyboardController: "fifo=/var/lib/maxiems/kbd/kbd-command\n" +
            "keyboard=/opt/maxiems/current/helpers/wvkbd-mobintl\n" +
            "\"$keyboard\" & keyboard_pid=$!\n" +
            "\"$keyboard\" -l dialer & keyboard_pid=$!\n");

        Assert.Throws<InvalidDataException>(
            () => BootstrapPayloadAssets.ValidateCompatibility(payload.Path));
    }

    [TestMethod]
    public void WildcardKeyboardSudoersIsRejectedBeforeTargetMutation()
    {
        using var payload = CreatePayload(ProfileAwareSudoers +
            "/usr/local/sbin/maxiems-keyboard *\n");

        Assert.Throws<InvalidDataException>(
            () => BootstrapPayloadAssets.ValidateCompatibility(payload.Path));
    }

    [TestMethod]
    public void MissingFixedKeyboardRecoveryCommandIsRejected()
    {
        using var payload = CreatePayload(ProfileAwareSudoers.Replace(
            "/usr/local/sbin/maxiems-keyboard force-normal\n", string.Empty, StringComparison.Ordinal));
        Assert.Throws<InvalidDataException>(() => BootstrapPayloadAssets.ValidateCompatibility(payload.Path));
    }

    [TestMethod]
    public void AdditionalArbitraryKeyboardCommandIsRejected()
    {
        using var payload = CreatePayload(ProfileAwareSudoers +
            "/usr/local/sbin/maxiems-keyboard reboot\n");
        Assert.Throws<InvalidDataException>(() => BootstrapPayloadAssets.ValidateCompatibility(payload.Path));
    }

    private const string ProfileAwareSudoers =
        "/usr/local/libexec/maxiems-deploy-helper bootstrap-admin-password *, \\\n" +
        "/usr/local/libexec/maxiems-deploy-helper runtime-config managed, \\\n" +
        "/usr/local/libexec/maxiems-deploy-helper runtime-config preserve, \\\n" +
        "/usr/local/libexec/maxiems-deploy-helper bms-setup real, \\\n" +
        "/usr/local/libexec/maxiems-deploy-helper bms-setup demo, \\\n" +
        "/usr/local/libexec/maxiems-deploy-helper bms-migrate-demo-to-real, \\\n" +
        "/usr/local/libexec/maxiems-deploy-helper diagnostics, \\\n" +
        "/usr/local/sbin/maxiems-journal-helper status, \\\n" +
        "/usr/local/sbin/maxiems-journal-helper configure *, \\\n" +
        "/usr/local/sbin/maxiems-keyboard normal, \\\n" +
        "/usr/local/sbin/maxiems-keyboard dialer, \\\n" +
        "/usr/local/sbin/maxiems-keyboard hide\n" +
        "/usr/local/sbin/maxiems-keyboard force-normal\n";

    private static TemporaryPayload CreatePayload(
        string sudoers, string? deployHelper = null, bool includeKiosk = true,
        string? kioskUnit = null, string? kioskProfile = null,
        string? kioskSway = null, string? keyboardController = null, string? bootstrapHelper = null,
        bool supportSway = false, bool supportChromium = false, bool supportRealToDemo = false,
        bool supportBootLogos = false, bool supportModbusConfigRepair = false)
    {
        var payload = new TemporaryPayload();
        using var archive = ZipFile.Open(payload.Path, ZipArchiveMode.Create);
        Add(archive, "remote/etc/sudoers.d/maxiems-deployer", sudoers);
        Add(archive, "remote/usr/local/libexec/maxiems-bootstrap-helper", bootstrapHelper ?? """
            if [[ "$#" == 1 && "$1" == inspect-installed ]]; then
                inspect_installed
                exit
            fi
            """);
        var defaultDeployHelper = """
            install-prerequisites|install-sway|install-chromium)
                require_arg_count 1 "$#"
                ;;
            bootstrap-config|bootstrap-admin-password)
                require_arg_count 3 "$#"
                ;;
            runtime-config)
                require_arg_count 2 "$#"
                [[ "$2" == 'managed' || "$2" == 'preserve' ]] || die 'invalid kiosk mode'
                ;;
            bms-setup)
                require_arg_count 2 "$#"
                [[ "$2" == 'real' || "$2" == 'demo' ]] || die 'invalid BMS deployment profile'
                ;;
            bms-ready|bms-migrate-demo-to-real)
                require_arg_count 1 "$#"
                ;;
            status|diagnostics)
                require_arg_count 1 "$#"
                ;;
            """;
        if (supportRealToDemo)
            defaultDeployHelper = defaultDeployHelper.Replace("bms-ready|bms-migrate-demo-to-real)",
                "bms-ready|bms-migrate-demo-to-real|bms-migrate-real-to-demo)", StringComparison.Ordinal);
        if (supportBootLogos)
        {
            defaultDeployHelper += "\ninstall-boot-logos)\n    require_arg_count 1 \"$#\"\n    ;;\n";
            Add(archive, "boot-logos/logo.bmp", "BMlogo fixture");
            Add(archive, "boot-logos/logo_kernel.bmp", "BMkernel logo fixture");
        }
        Add(archive, "remote/usr/local/libexec/maxiems-deploy-helper", deployHelper ?? defaultDeployHelper);
        Add(archive, "remote/usr/local/libexec/maxiems-deploy-ops",
            (supportModbusConfigRepair ? "repair_modbus_server_for_transaction\n" : string.Empty) +
            "bootstrap-admin-password) install_bootstrap_config \"$2\" \"$3\" true ;;\n" +
            "if [[ \"$2\" == 'managed' ]]; then\n" +
            "bms-setup) /usr/local/libexec/maxiems-bms-setup setup \"$2\" ;;\n" +
            "bms-migrate-demo-to-real) /usr/local/libexec/maxiems-bms-setup migrate-demo-to-real ;;\n" +
            "diagnostics)\n  diagnostics\n  ;;\n" +
            (supportRealToDemo ? "bms-migrate-real-to-demo) /usr/local/libexec/maxiems-bms-setup migrate-real-to-demo ;;\n" : string.Empty) +
            (supportSway ? "install-sway) /usr/local/libexec/maxiems-prerequisite-ops --install-sway ;;\n" : string.Empty) +
            (supportChromium ? "install-chromium) /usr/local/libexec/maxiems-prerequisite-ops --install-chromium ;;\n" : string.Empty) +
            (supportBootLogos ? "install-boot-logos) install_boot_logos ;;\n" : string.Empty));
        if (supportSway)
            foreach (var package in new[] { "sway", "swaybg", "xwayland", "dbus-user-session", "fonts-dejavu-core" })
                Add(archive, $"prerequisites/ubuntu-24.04/arm64/{package}_1_arm64.deb", "fixture");
        var bmsSetupGate = "if os.geteuid() != 0 or (sys.argv[1:] not in (['setup', 'real'], ['setup', 'demo'], ['ready'], ['migrate-demo-to-real'])):\n";
        if (supportRealToDemo)
            bmsSetupGate = "if os.geteuid() != 0 or sys.argv[1:] not in (\n" +
                "    ['setup', 'real'], ['setup', 'demo'], ['ready'], ['migrate-demo-to-real'], ['migrate-real-to-demo']):\n";
        if (supportModbusConfigRepair)
            bmsSetupGate = bmsSetupGate.Replace("['migrate-real-to-demo']):\n",
                "['migrate-real-to-demo'],\n    ['modbus-server-repair-needed'], ['repair-modbus-server']):\n",
                StringComparison.Ordinal);
        Add(archive, "remote/usr/local/libexec/maxiems-bms-setup", bmsSetupGate);
        Add(archive, "remote/etc/systemd/system/maxiems-edge.service",
            "LogNamespace=maxiems-edge\n");
        Add(archive, "remote/usr/local/sbin/maxiems-journal-helper",
            "systemd-journald@maxiems-edge.service\nExpected seven integer journal limits\n");
        Add(archive, "remote/etc/systemd/journald@maxiems-edge.conf.d/60-maxiems-limits.conf",
            "[Journal]\nStorage=persistent\nCompress=yes\nSystemMaxUse=128M\nSystemKeepFree=1024M\n");
        if (includeKiosk)
        {
            Add(archive, "remote/etc/systemd/system/maxiems-kiosk.service",
                kioskUnit ?? "User=admin\n" +
                "Group=admin\n" +
                "ExecStart=/usr/bin/python3 /opt/maxiems/current/remote/usr/local/libexec/maxiems-kiosk-supervisor\n" +
                "WantedBy=multi-user.target\n");
            Add(archive, "remote/etc/sway/maxiems-kiosk.conf",
                kioskSway ?? "output DSI-1 transform 270\n" +
                "input type:touch {\ncalibration_matrix 0 -1 1 1 0 0\n}\n" +
                "exec /opt/maxiems/current/helpers/maxiems-keyboard-controller\n");
            Add(archive, "remote/usr/local/libexec/maxiems-kiosk-supervisor",
                "URL = \"http://localhost:80\"\nWAYLAND_DISPLAY = True\nstat.S_ISSOCK(value)\n");
            Add(archive,
                "remote/etc/systemd/system/getty@tty1.service.d/90-maxiems-kiosk-autologin.conf",
                "[Service]\nExecStart=\n" +
                "ExecStart=-/sbin/agetty --autologin admin --noclear %I $TERM\n");
            Add(archive, "remote/etc/profile.d/90-maxiems-kiosk-sway.sh", kioskProfile ??
                "maxiems_kiosk_tty=$(/usr/bin/tty 2>/dev/null) || maxiems_kiosk_tty=\n" +
                "if [ \"$(/usr/bin/id -un)\" = admin ] && \\\n" +
                "    [ -z \"${SSH_CONNECTION:-}\" ] && \\\n" +
                "    [ -z \"${SSH_TTY:-}\" ] && \\\n" +
                "    [ \"$maxiems_kiosk_tty\" = /dev/tty1 ]; then\n" +
                "    unset WAYLAND_DISPLAY DISPLAY\n" +
                "    exec /usr/bin/sway\nfi\n");
            Add(archive, "helpers/maxiems-keyboard-controller",
                keyboardController ?? "fifo=/var/lib/maxiems/kbd/kbd-command\n" +
                "keyboard=/opt/maxiems/current/helpers/wvkbd-mobintl\n" +
                "stop_keyboard() {\n" +
                "kill -KILL -- \"${pids[@]}\" 2>/dev/null || true\n}\n" +
                "if stop_keyboard; then\n\"$keyboard\" --non-exclusive &\nfi\n" +
                "\"$keyboard\" --non-exclusive -l dialer &\n");
            Add(archive, "remote/usr/local/sbin/maxiems-keyboard",
                "case \"$1\" in normal|dialer|hide|force-normal) ;; esac\n");
            var keyboard = new byte[20];
            keyboard[0] = 0x7f;
            keyboard[1] = (byte)'E';
            keyboard[2] = (byte)'L';
            keyboard[3] = (byte)'F';
            keyboard[4] = 2;
            keyboard[5] = 1;
            keyboard[18] = 183;
            Add(archive, "helpers/wvkbd-mobintl", keyboard);
        }
        return payload;
    }

    private static void Add(ZipArchive archive, string path, string content)
    {
        var entry = archive.CreateEntry(path);
        using var writer = new StreamWriter(entry.Open());
        writer.Write(content);
    }

    private static void Add(ZipArchive archive, string path, byte[] content)
    {
        var entry = archive.CreateEntry(path);
        using var stream = entry.Open();
        stream.Write(content);
    }

    private sealed class TemporaryPayload : IDisposable
    {
        public string Path
        {
            get;
        } = System.IO.Path.Combine(
            System.IO.Path.GetTempPath(), $"maxiems-bootstrap-{Guid.NewGuid():N}.zip");

        public void Dispose() => File.Delete(Path);
    }
}
