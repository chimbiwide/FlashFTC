//! One-command pit & setup diagnostics (`flash doctor`).
//!
//! Zero external crates, runs in ~80-110 ms on a USB Control Hub, and verifies:
//! 1. ADB binary & server (`127.0.0.1:5037`) + Linux REV Control Hub (`2207:0011`) udev rule check
//! 2. Target Control Hub (USB & Wi-Fi devices, Android version, `wlan0` IP, Wi-Fi ADB port)
//! 3. Robot Controller app (`com.qualcomm.ftcrobotcontroller` installed & running PID)
//! 4. FlashFTC runtime (`127.0.0.1:18345` reachable, version, base APK fp, OpMode, dashboards)
//! 5. Local fast-deploy toolchain (`flashd` binary + status, `project-spec.json`, `.run/FlashFTC*.run.xml`)

use std::fs;
use std::path::{Path, PathBuf};
use std::time::{Duration, Instant};

use crate::adb::{
    find_adb_binary, AdbClient, AdbDevice, AdbError, ConnectionConfig, FlashHttpClient, HubInfo,
    TransportType,
};
use crate::cli::CLI_VERSION;
use crate::daemon::{
    discover_ftc_project, find_daemon_binary, DaemonClient, DaemonPingResponse, FtcProject,
};
use crate::protocol::{RuntimeStatus, ROBOT_CONTROLLER_PACKAGE};
use crate::term::Style;

pub const REV_CONTROL_HUB_USB_VENDOR: &str = "2207";
pub const REV_CONTROL_HUB_USB_PRODUCT: &str = "0011";

pub const LINUX_UDEV_FIX_LINES: [&str; 3] = [
    r#"echo 'SUBSYSTEM=="usb", ATTR{idVendor}=="2207", ATTR{idProduct}=="0011", MODE="0666", GROUP="plugdev"' | sudo tee /etc/udev/rules.d/52-rev-control-hub.rules"#,
    "sudo udevadm control --reload-rules && sudo udevadm trigger",
    "adb kill-server && adb start-server",
];

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum CheckStatus {
    Ok,
    Warn,
    Fail,
}

impl CheckStatus {
    pub fn label(self) -> &'static str {
        match self {
            CheckStatus::Ok => "[OK]",
            CheckStatus::Warn => "[WARN]",
            CheckStatus::Fail => "[FAIL]",
        }
    }

    pub fn styled_label(self, style: Style) -> String {
        match self {
            CheckStatus::Ok => style.bold_green(self.label()),
            CheckStatus::Warn => style.bold_yellow(self.label()),
            CheckStatus::Fail => style.bold_red(self.label()),
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct DoctorCheck {
    pub category: String,
    pub status: CheckStatus,
    pub summary: String,
    pub details: Vec<String>,
    pub fix_lines: Vec<String>,
}

impl DoctorCheck {
    pub fn ok(category: impl Into<String>, summary: impl Into<String>) -> Self {
        Self {
            category: category.into(),
            status: CheckStatus::Ok,
            summary: summary.into(),
            details: Vec::new(),
            fix_lines: Vec::new(),
        }
    }

    pub fn warn(category: impl Into<String>, summary: impl Into<String>) -> Self {
        Self {
            category: category.into(),
            status: CheckStatus::Warn,
            summary: summary.into(),
            details: Vec::new(),
            fix_lines: Vec::new(),
        }
    }

    pub fn fail(category: impl Into<String>, summary: impl Into<String>) -> Self {
        Self {
            category: category.into(),
            status: CheckStatus::Fail,
            summary: summary.into(),
            details: Vec::new(),
            fix_lines: Vec::new(),
        }
    }

    pub fn with_detail(mut self, detail: impl Into<String>) -> Self {
        self.details.push(detail.into());
        self
    }

    pub fn with_fix(mut self, fix: impl Into<String>) -> Self {
        self.fix_lines.push(fix.into());
        self
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct DoctorReport {
    pub checks: Vec<DoctorCheck>,
    pub elapsed_ms: u64,
}

impl DoctorReport {
    pub fn ok_count(&self) -> usize {
        self.checks
            .iter()
            .filter(|c| c.status == CheckStatus::Ok)
            .count()
    }

    pub fn warn_count(&self) -> usize {
        self.checks
            .iter()
            .filter(|c| c.status == CheckStatus::Warn)
            .count()
    }

    pub fn fail_count(&self) -> usize {
        self.checks
            .iter()
            .filter(|c| c.status == CheckStatus::Fail)
            .count()
    }

    pub fn render(&self, style: Style) -> String {
        let mut out = String::new();
        out.push_str(&format!(
            "{} {}\n\n",
            style.bold("FlashFTC Doctor"),
            style.dim(&format!("(v{CLI_VERSION})"))
        ));

        for check in &self.checks {
            let tag = format!("{:<6}", check.status.label());
            let styled_tag = match check.status {
                CheckStatus::Ok => style.bold_green(&tag),
                CheckStatus::Warn => style.bold_yellow(&tag),
                CheckStatus::Fail => style.bold_red(&tag),
            };
            let cat = format!("{:<20}", check.category);
            let cat_styled = style.bold(&cat);
            out.push_str(&format!("  {styled_tag} {cat_styled} {}\n", check.summary));
            for detail in &check.details {
                out.push_str(&format!("         {}\n", style.dim(detail)));
            }
            if !check.fix_lines.is_empty() {
                if check.fix_lines.len() == 1 {
                    out.push_str(&format!(
                        "         {} {}\n",
                        style.yellow("Fix:"),
                        check.fix_lines[0]
                    ));
                } else {
                    out.push_str(&format!("         {}\n", style.yellow("Fix:")));
                    for line in &check.fix_lines {
                        out.push_str(&format!("           {line}\n"));
                    }
                }
            }
        }

        out.push('\n');
        let ok = self.ok_count();
        let warn = self.warn_count();
        let fail = self.fail_count();
        let total = self.checks.len();
        let summary_line = if fail == 0 && warn == 0 {
            style.bold_green(&format!(
                "All {total} checks passed in {}ms - ready for fast deploys!",
                self.elapsed_ms
            ))
        } else if fail == 0 {
            style.bold_yellow(&format!(
                "{ok}/{total} passed, {warn} warning(s) in {}ms",
                self.elapsed_ms
            ))
        } else {
            style.bold_red(&format!(
                "{ok}/{total} passed, {warn} warning(s), {fail} failed in {}ms",
                self.elapsed_ms
            ))
        };
        out.push_str(&summary_line);
        out.push('\n');
        out
    }
}

/// Runs all 5 FlashFTC diagnostic checks against the live host and Control Hub.
pub fn run_doctor(
    config: &ConnectionConfig,
    project_dir: Option<&Path>,
    verbose: bool,
) -> DoctorReport {
    let t0 = Instant::now();
    let mut doctor_cfg = config.clone();
    // Keep doctor crisp and non-blocking even when a Control Hub Wi-Fi IP is unreachable.
    doctor_cfg.connect_timeout = doctor_cfg.connect_timeout.min(Duration::from_millis(800));
    doctor_cfg.read_timeout = doctor_cfg.read_timeout.min(Duration::from_secs(3));

    let adb_bin = find_adb_binary(doctor_cfg.adb_path.as_deref());
    let adb = AdbClient::from_config(&doctor_cfg);

    let mut checks = Vec::with_capacity(8);

    // 1. ADB binary & server (+ Linux REV Control Hub 2207:0011 udev check)
    let adb_ver = adb.server_version();
    let devices_res = match &adb_ver {
        Ok(_) => Some(adb.list_devices()),
        Err(_) => None,
    };
    let devices: Vec<AdbDevice> = devices_res
        .as_ref()
        .and_then(|r| r.as_ref().ok())
        .cloned()
        .unwrap_or_default();

    let has_online_usb = devices
        .iter()
        .any(|d| d.transport == TransportType::Usb && d.is_online());
    let linux_rev_usb_present = if !has_online_usb {
        detect_rev_hub_on_host_usb()
    } else {
        false
    };

    checks.push(build_adb_check(
        &doctor_cfg.adb_host,
        doctor_cfg.adb_port,
        adb_bin.as_deref(),
        &adb_ver,
        &devices,
        linux_rev_usb_present,
    ));

    // 2. Target Control Hub + parallel on-hub & local checks
    let daemon = DaemonClient::default();
    let (target_device, hub_info, runtime_status, daemon_bin, daemon_ping, project_res) =
        if adb_ver.is_ok() {
            let target_res = adb.resolve_target_with_devices(&doctor_cfg, devices.clone());
            match target_res {
                Ok(dev) => {
                    let http = FlashHttpClient::new(adb.clone(), doctor_cfg.server_port);
                    let (info, status_res, daemon_bin, daemon_ping, project_res) =
                        std::thread::scope(|scope| {
                            let inspect_handle = scope.spawn(|| adb.inspect_hub(&dev).ok());
                            let status_res = http.get_status(&dev.serial);
                            let daemon_bin = find_daemon_binary();
                            let daemon_ping = daemon.ping().ok();
                            let project_res = discover_ftc_project(project_dir);
                            let info = inspect_handle.join().ok().flatten();
                            (info, status_res, daemon_bin, daemon_ping, project_res)
                        });
                    checks.push(build_hub_check(
                        &devices,
                        Ok(&dev),
                        info.as_ref(),
                        doctor_cfg.wifi_port,
                        linux_rev_usb_present,
                        verbose,
                    ));
                    (
                        Some(dev),
                        info,
                        Some(status_res),
                        daemon_bin,
                        daemon_ping,
                        project_res,
                    )
                }
                Err(err) => {
                    checks.push(build_hub_check(
                        &devices,
                        Err(&err),
                        None,
                        doctor_cfg.wifi_port,
                        linux_rev_usb_present,
                        verbose,
                    ));
                    (
                        None,
                        None,
                        None,
                        find_daemon_binary(),
                        daemon.ping().ok(),
                        discover_ftc_project(project_dir),
                    )
                }
            }
        } else {
            checks.push(
                DoctorCheck::fail("Target Control Hub", "Skipped (ADB server unreachable)")
                    .with_fix("Fix ADB server above, then re-run 'flash doctor'"),
            );
            (
                None,
                None,
                None,
                find_daemon_binary(),
                daemon.ping().ok(),
                discover_ftc_project(project_dir),
            )
        };

    // 3. Robot Controller App
    checks.push(build_rc_app_check(
        target_device.as_ref(),
        hub_info.as_ref(),
    ));

    // 4. FlashFTC Runtime (127.0.0.1:<serverPort>)
    if let Some(status_res) = runtime_status {
        checks.push(build_runtime_check(
            doctor_cfg.server_port,
            &status_res,
            hub_info.as_ref(),
        ));
    } else {
        checks.push(
            DoctorCheck::fail(
                "FlashFTC Runtime",
                format!(
                    "Skipped (no target hub for 127.0.0.1:{})",
                    doctor_cfg.server_port
                ),
            )
            .with_fix("Connect a Control Hub over USB or Wi-Fi ADB, then re-run 'flash doctor'"),
        );
    }

    // 5. Local Fast-Deploy Toolchain (flashd + project-spec.json + Android Studio .run/)
    checks.push(build_daemon_check(
        daemon_bin.as_deref(),
        daemon_ping.as_ref(),
        &daemon.socket_path,
    ));

    checks.push(build_project_spec_check(project_res.as_ref().ok()));
    checks.push(build_ide_configs_check(
        project_res.as_ref().ok(),
        verbose,
    ));

    DoctorReport {
        checks,
        elapsed_ms: t0.elapsed().as_millis() as u64,
    }
}

pub fn build_adb_check(
    adb_host: &str,
    adb_port: u16,
    adb_bin: Option<&Path>,
    server_version: &Result<u32, AdbError>,
    devices: &[AdbDevice],
    linux_rev_usb_missing_udev: bool,
) -> DoctorCheck {
    let bin_desc = adb_bin
        .map(|p| p.display().to_string())
        .unwrap_or_else(|| "not found on PATH / ANDROID_HOME".to_owned());

    match server_version {
        Ok(ver) => {
            let has_perm_denied_dev = devices
                .iter()
                .any(|d| d.state.eq_ignore_ascii_case("no permissions") || d.state == "no");
            if linux_rev_usb_missing_udev || has_perm_denied_dev {
                let mut chk = DoctorCheck::warn(
                    "ADB Server",
                    format!("{adb_host}:{adb_port} reachable (protocol v{ver}), but Linux USB permissions block REV Control Hub (2207:0011)"),
                )
                .with_detail(format!("Binary: {bin_desc}"));
                for line in LINUX_UDEV_FIX_LINES {
                    chk = chk.with_fix(line);
                }
                chk
            } else if adb_bin.is_none() {
                DoctorCheck::warn(
                    "ADB Server",
                    format!("{adb_host}:{adb_port} reachable (protocol v{ver}), but 'adb' binary not on PATH"),
                )
                .with_detail(format!("Binary: {bin_desc}"))
                .with_fix("Add Android SDK platform-tools to PATH or set ANDROID_HOME")
            } else {
                DoctorCheck::ok(
                    "ADB Server",
                    format!("{adb_host}:{adb_port} reachable (protocol v{ver})"),
                )
                .with_detail(format!("Binary: {bin_desc}"))
            }
        }
        Err(err) => {
            let mut chk = DoctorCheck::fail(
                "ADB Server",
                format!("{adb_host}:{adb_port} unreachable ({err})"),
            )
            .with_detail(format!("Binary: {bin_desc}"));
            if adb_bin.is_some() {
                chk = chk.with_fix("adb start-server");
            } else {
                chk = chk.with_fix(
                    "Install Android SDK platform-tools, set ANDROID_HOME, then run 'adb start-server'",
                );
            }
            if linux_rev_usb_missing_udev {
                for line in LINUX_UDEV_FIX_LINES {
                    chk = chk.with_fix(line);
                }
            }
            chk
        }
    }
}

pub fn build_hub_check(
    devices: &[AdbDevice],
    target: Result<&AdbDevice, &AdbError>,
    hub_info: Option<&HubInfo>,
    default_wifi_port: u16,
    linux_rev_usb_missing_udev: bool,
    verbose: bool,
) -> DoctorCheck {
    match target {
        Ok(dev) => {
            let mut chk = DoctorCheck::ok("Target Control Hub", dev.display_name());
            if devices.len() > 1 || verbose {
                let listed = devices
                    .iter()
                    .map(|d| format!("{} [{}]", d.display_name(), d.state))
                    .collect::<Vec<_>>()
                    .join("; ");
                if !listed.is_empty() {
                    chk = chk.with_detail(format!("ADB devices ({}): {listed}", devices.len()));
                }
            }
            if let Some(info) = hub_info {
                let android_str = if !info.android_release.is_empty() {
                    format!(
                        "Android {} (API {}, {})",
                        info.android_release, info.sdk_int, info.cpu_abi
                    )
                } else {
                    "Android version unavailable".to_owned()
                };
                let wlan_str = info.wlan_ip.as_deref().unwrap_or("n/a");
                let tcp_str = info
                    .adb_tcp_port
                    .map(|p| p.to_string())
                    .unwrap_or_else(|| format!("disabled (default {default_wifi_port})"));
                chk = chk.with_detail(format!(
                    "{android_str} | wlan0: {wlan_str} | Wi-Fi ADB port: {tcp_str}"
                ));
            }
            chk
        }
        Err(err) => {
            let mut chk = DoctorCheck::fail("Target Control Hub", format!("No target hub ({err})"));
            if !devices.is_empty() {
                let listed = devices
                    .iter()
                    .map(|d| format!("{} [{}]", d.display_name(), d.state))
                    .collect::<Vec<_>>()
                    .join("; ");
                chk = chk.with_detail(format!("ADB devices seen: {listed}"));
            }
            if linux_rev_usb_missing_udev {
                chk = chk.with_detail(
                    "Detected REV Control Hub USB device (VID:PID 2207:0011) in /sys/bus/usb/devices without ADB access.",
                );
                for line in LINUX_UDEV_FIX_LINES {
                    chk = chk.with_fix(line);
                }
            } else {
                chk = chk.with_fix(
                    "Connect Control Hub via USB-C cable, or join Control Hub Wi-Fi and run 'flash wifi'",
                );
            }
            chk
        }
    }
}

pub fn build_rc_app_check(
    target: Option<&AdbDevice>,
    hub_info: Option<&HubInfo>,
) -> DoctorCheck {
    if target.is_none() {
        return DoctorCheck::fail(
            "Robot Controller",
            "Skipped (no target Control Hub connected)",
        );
    }
    match hub_info {
        Some(info) if info.robot_controller_installed && info.robot_controller_running => {
            let pid_str = info
                .robot_controller_pid
                .map(|p| p.to_string())
                .unwrap_or_else(|| "?".to_owned());
            DoctorCheck::ok(
                "Robot Controller",
                format!("{ROBOT_CONTROLLER_PACKAGE} installed & running (PID {pid_str})"),
            )
        }
        Some(info) if info.robot_controller_installed => DoctorCheck::warn(
            "Robot Controller",
            format!("{ROBOT_CONTROLLER_PACKAGE} installed, but NOT running"),
        )
        .with_fix(
            "adb shell am start -n com.qualcomm.ftcrobotcontroller/org.firstinspires.ftc.robotcontroller.internal.PermissionValidatorWrapper",
        ),
        Some(_) => DoctorCheck::fail(
            "Robot Controller",
            format!("{ROBOT_CONTROLLER_PACKAGE} is NOT installed on target hub"),
        )
        .with_fix("./gradlew :TeamCode:installDebug"),
        None => DoctorCheck::warn(
            "Robot Controller",
            "Could not query package/PID state via adb shell",
        ),
    }
}

pub fn build_runtime_check(
    server_port: u16,
    status_res: &Result<RuntimeStatus, AdbError>,
    hub_info: Option<&HubInfo>,
) -> DoctorCheck {
    match status_res {
        Ok(st) => {
            let fp_short: String = st
                .base_apk_fingerprint
                .as_deref()
                .map(|s| s.chars().take(12).collect())
                .filter(|s: &String| !s.is_empty())
                .unwrap_or_else(|| "n/a".to_owned());
            let hot_str = if st.hot_loaded {
                let gen_id = st.generation_id.as_deref().unwrap_or("active");
                if st.delta_depth > 0 {
                    format!("active (gen={gen_id}, depth={})", st.delta_depth)
                } else {
                    format!("active (gen={gen_id})")
                }
            } else {
                "base APK (ready for hot-reload)".to_owned()
            };
            let op_str = match (&st.active_op_mode, st.op_mode_running) {
                (Some(name), true) if !name.is_empty() => format!("{name} (running)"),
                (Some(name), false) if !name.is_empty() => format!("{name} (idle)"),
                _ => "none (idle)".to_owned(),
            };
            let dash_str = if st.detected_dashboards.is_empty() {
                "none".to_owned()
            } else {
                st.detected_dashboards.join(", ")
            };

            let summary = format!(
                "ONLINE on 127.0.0.1:{server_port} (v{}, uptime {}s, {} OpModes)",
                st.runtime_version,
                st.uptime_ms / 1000,
                st.loaded_op_modes.len(),
            );
            let active_warning = st
                .active_warning
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty());
            let last_error = st
                .last_error
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty());

            let mut chk = if active_warning.is_some() || last_error.is_some() {
                DoctorCheck::warn("FlashFTC Runtime", summary)
            } else {
                DoctorCheck::ok("FlashFTC Runtime", summary)
            };
            if let Some(warn) = active_warning {
                chk = chk
                    .with_detail(format!("Active warning: {warn}"))
                    .with_fix(
                        "Run 'flash' or 'flash clear' to clear the Driver Hub warning banner",
                    );
            }
            if let Some(err) = last_error {
                if active_warning != Some(err) {
                    chk = chk.with_detail(format!("Last error: {err}"));
                }
            }
            chk = chk
                .with_detail(format!("Base APK fp: {fp_short} | Hot-load: {hot_str}"))
                .with_detail(format!("Active OpMode: {op_str} | Dashboards: {dash_str}"));
            chk
        }
        Err(AdbError::ServerUnreachable { .. } | AdbError::DeviceTcpUnreachable { .. }) => {
            let mut chk = DoctorCheck::fail(
                "FlashFTC Runtime",
                format!("NOT REACHABLE on 127.0.0.1:{server_port}"),
            );
            if hub_info.is_some_and(|i| !i.robot_controller_running) {
                chk = chk.with_detail("Robot Controller app is not running yet.");
            }
            chk.with_fix(
                "Apply id 'com.flashftc' in TeamCode/build.gradle and run './gradlew :TeamCode:installDebug' once",
            )
        }
        Err(err) => DoctorCheck::fail(
            "FlashFTC Runtime",
            format!("Error querying 127.0.0.1:{server_port}: {err}"),
        ),
    }
}

pub fn build_daemon_check(
    daemon_bin: Option<&Path>,
    ping: Option<&DaemonPingResponse>,
    socket_path: &Path,
) -> DoctorCheck {
    match (ping, daemon_bin) {
        (Some(pong), bin) => {
            let mut chk = DoctorCheck::ok(
                "flashd Daemon",
                format!(
                    "RUNNING (pid={}, v{}, uptime={}s, {} active project(s))",
                    pong.pid,
                    pong.version,
                    pong.uptime_ms / 1000,
                    pong.active_projects,
                ),
            );
            if let Some(p) = bin {
                chk = chk.with_detail(format!("Binary: {} | Socket: {}", p.display(), socket_path.display()));
            } else {
                chk = chk.with_detail(format!("Socket: {}", socket_path.display()));
            }
            chk
        }
        (None, Some(bin)) => DoctorCheck::ok(
            "flashd Daemon",
            "READY (stopped - auto-starts on first 'flash' deploy)",
        )
        .with_detail(format!("Binary: {}", bin.display())),
        (None, None) => DoctorCheck::fail(
            "flashd Daemon",
            "Stopped and 'flashd' executable was not found",
        )
        .with_fix("./gradlew :flashftc-daemon:installDist  (or set FLASHFTC_DAEMON=/path/to/flashd)"),
    }
}

pub fn build_project_spec_check(project: Option<&FtcProject>) -> DoctorCheck {
    match project {
        Some(proj) if proj.spec_path.is_file() => DoctorCheck::ok(
            "Project Spec",
            format!("Found ({})", proj.spec_path.display()),
        ),
        Some(proj) => DoctorCheck::warn(
            "Project Spec",
            format!("Missing ({})", proj.spec_path.display()),
        )
        .with_fix(format!(
            "./gradlew {}:flashExportSpec --configuration-cache",
            proj.module_path
        )),
        None => DoctorCheck::warn(
            "Project Spec",
            "No FTC project (TeamCode/) found in current directory",
        )
        .with_fix("Run from your FTC repo root or pass '--project <path-to-ftc-repo>'"),
    }
}

pub fn build_ide_configs_check(project: Option<&FtcProject>, verbose: bool) -> DoctorCheck {
    let Some(proj) = project else {
        return DoctorCheck::warn(
            "Android Studio IDE",
            "Skipped (no FTC project detected)",
        )
        .with_fix("Run 'flash init-ide --project <path-to-ftc-repo>'");
    };

    let configs = list_flashftc_ide_configs(&proj.root_dir);
    if !configs.is_empty() {
        let mut chk = DoctorCheck::ok(
            "Android Studio IDE",
            format!(
                "{} FlashFTC run configuration(s) in {}/.run",
                configs.len(),
                proj.root_dir.display()
            ),
        );
        if verbose {
            chk = chk.with_detail(format!("Configs: {}", configs.join(", ")));
        }
        chk
    } else {
        DoctorCheck::warn(
            "Android Studio IDE",
            format!("No .run/FlashFTC*.run.xml configs in {}", proj.root_dir.display()),
        )
        .with_fix(format!(
            "flash init-ide  (or ./gradlew {}:flashInitIde --configuration-cache)",
            proj.module_path
        ))
    }
}

/// Lists all `FlashFTC*.run.xml` filenames under `<root_dir>/.run/` (sorted, never panics).
pub fn list_flashftc_ide_configs(root_dir: &Path) -> Vec<String> {
    let run_dir = root_dir.join(".run");
    let Ok(entries) = fs::read_dir(&run_dir) else {
        return Vec::new();
    };
    let mut found = Vec::new();
    for entry in entries.flatten() {
        let Ok(ft) = entry.file_type() else {
            continue;
        };
        if !ft.is_file() {
            continue;
        }
        let name = entry.file_name().to_string_lossy().into_owned();
        if name.starts_with("FlashFTC") && name.ends_with(".run.xml") {
            found.push(name);
        }
    }
    found.sort();
    found
}

/// Checks Linux `/sys/bus/usb/devices` for a connected REV Control Hub (`idVendor=2207`,
/// `idProduct=0011`). Always returns `false` on non-Linux OSes.
pub fn detect_rev_hub_on_host_usb() -> bool {
    #[cfg(target_os = "linux")]
    {
        detect_rev_hub_in_sysfs(Path::new("/sys/bus/usb/devices"))
    }
    #[cfg(not(target_os = "linux"))]
    {
        false
    }
}

/// Scans a sysfs USB device directory tree (e.g. `/sys/bus/usb/devices`) for a REV Control Hub
/// matching `idVendor == 2207` and `idProduct == 0011`. Never panics on missing/unreadable entries.
pub fn detect_rev_hub_in_sysfs(sysfs_usb_root: &Path) -> bool {
    let Ok(entries) = fs::read_dir(sysfs_usb_root) else {
        return false;
    };
    for entry in entries.flatten() {
        let dir: PathBuf = entry.path();
        if !dir.is_dir() {
            continue;
        }
        let Ok(vendor) = fs::read_to_string(dir.join("idVendor")) else {
            continue;
        };
        if !vendor.trim().eq_ignore_ascii_case(REV_CONTROL_HUB_USB_VENDOR) {
            continue;
        }
        let Ok(product) = fs::read_to_string(dir.join("idProduct")) else {
            continue;
        };
        if product
            .trim()
            .eq_ignore_ascii_case(REV_CONTROL_HUB_USB_PRODUCT)
        {
            return true;
        }
    }
    false
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::env;

    #[test]
    fn detects_rev_control_hub_2207_0011_in_sysfs_without_panicking() {
        let tmp = env::temp_dir().join(format!("flashftc_sysfs_test_{}", std::process::id()));
        let _ = fs::remove_dir_all(&tmp);
        fs::create_dir_all(tmp.join("1-1")).unwrap();
        fs::create_dir_all(tmp.join("1-2")).unwrap();
        // Other USB device (not REV)
        fs::write(tmp.join("1-1/idVendor"), "1d6b\n").unwrap();
        fs::write(tmp.join("1-1/idProduct"), "0002\n").unwrap();
        // Missing product file (should not panic)
        fs::write(tmp.join("1-2/idVendor"), "2207\n").unwrap();
        assert!(!detect_rev_hub_in_sysfs(&tmp));

        // Add REV Control Hub 2207:0011
        fs::create_dir_all(tmp.join("1-3")).unwrap();
        fs::write(tmp.join("1-3/idVendor"), "2207\n").unwrap();
        fs::write(tmp.join("1-3/idProduct"), "0011\n").unwrap();
        assert!(detect_rev_hub_in_sysfs(&tmp));

        // Nonexistent path safely returns false
        assert!(!detect_rev_hub_in_sysfs(&tmp.join("does-not-exist")));
        let _ = fs::remove_dir_all(&tmp);
    }

    #[test]
    fn emits_exact_3_line_linux_udev_fix_when_rev_hub_blocked() {
        let adb_chk = build_adb_check(
            "127.0.0.1",
            5037,
            Some(Path::new("/usr/bin/adb")),
            &Ok(41),
            &[],
            true,
        );
        assert_eq!(adb_chk.status, CheckStatus::Warn);
        assert_eq!(adb_chk.fix_lines.len(), 3);
        assert!(adb_chk.fix_lines[0].contains("52-rev-control-hub.rules"));
        assert!(adb_chk.fix_lines[0].contains("2207"));
        assert!(adb_chk.fix_lines[0].contains("0011"));
        assert!(adb_chk.fix_lines[1].contains("udevadm control --reload-rules"));
        assert!(adb_chk.fix_lines[2].contains("adb kill-server"));
    }

    #[test]
    fn renders_clean_plain_and_ansi_doctor_reports() {
        let report = DoctorReport {
            checks: vec![
                DoctorCheck::ok("ADB Server", "127.0.0.1:5037 reachable (protocol v41)")
                    .with_detail("Binary: /usr/bin/adb"),
                DoctorCheck::warn("Android Studio IDE", "No .run/FlashFTC*.run.xml configs")
                    .with_fix("flash init-ide"),
                DoctorCheck::fail("FlashFTC Runtime", "NOT REACHABLE on 127.0.0.1:18345")
                    .with_fix("./gradlew :TeamCode:installDebug"),
            ],
            elapsed_ms: 14,
        };

        let plain = report.render(Style::plain());
        assert!(!plain.contains('\x1b'), "plain render must contain zero ANSI codes");
        assert!(plain.contains("[OK]   ADB Server"));
        assert!(plain.contains("[WARN] Android Studio IDE"));
        assert!(plain.contains("[FAIL] FlashFTC Runtime"));
        assert!(plain.contains("Fix: flash init-ide"));
        assert!(plain.contains("1/3 passed, 1 warning(s), 1 failed in 14ms"));

        let colored = report.render(Style::ansi());
        assert!(colored.contains("\x1b[1;32m[OK]  \x1b[0m"));
        assert!(colored.contains("\x1b[1;33m[WARN]\x1b[0m"));
        assert!(colored.contains("\x1b[1;31m[FAIL]\x1b[0m"));
    }

    #[test]
    fn runtime_and_ide_checks_handle_dashboards_and_run_xml_files() {
        let status = RuntimeStatus {
            protocol_version: 1,
            runtime_version: "0.5.0".into(),
            hot_loaded: true,
            generation_id: Some("gen-42".into()),
            sha256: Some("abcdef123456".into()),
            pending_generation_id: None,
            active_op_mode: Some("TeleOpDrive".into()),
            op_mode_running: false,
            event_loop_bound: true,
            uptime_ms: 120_000,
            base_apk_update_time_ms: 0,
            base_apk_fingerprint: Some("deadbeefcafebabe9999".into()),
            loaded_op_modes: vec![],
            last_error: None,
            active_warning: None,
            delta_depth: 2,
            detected_dashboards: vec!["Panels".into(), "Pedro".into(), "FtcDashboard".into()],
        };
        let rt_chk = build_runtime_check(18345, &Ok(status), None);
        assert_eq!(rt_chk.status, CheckStatus::Ok);
        assert!(rt_chk.summary.contains("ONLINE"));
        assert!(rt_chk.details.iter().any(|d| d.contains("deadbeefcafe")));
        assert!(rt_chk
            .details
            .iter()
            .any(|d| d.contains("Panels, Pedro, FtcDashboard")));

        let tmp = env::temp_dir().join(format!("flashftc_ide_test_{}", std::process::id()));
        let _ = fs::remove_dir_all(&tmp);
        fs::create_dir_all(tmp.join(".run")).unwrap();
        fs::write(tmp.join(".run/FlashFTC Deploy (Native Fast).run.xml"), "<component/>").unwrap();
        fs::write(tmp.join(".run/FlashFTC Watch (Auto-Deploy).run.xml"), "<component/>").unwrap();
        fs::write(tmp.join(".run/OtherConfig.run.xml"), "<component/>").unwrap();

        let configs = list_flashftc_ide_configs(&tmp);
        assert_eq!(configs.len(), 2);
        assert_eq!(configs[0], "FlashFTC Deploy (Native Fast).run.xml");
        assert_eq!(configs[1], "FlashFTC Watch (Auto-Deploy).run.xml");

        let proj = FtcProject {
            root_dir: tmp.clone(),
            module_dir: tmp.join("TeamCode"),
            module_path: ":TeamCode".into(),
            spec_path: tmp.join("TeamCode/build/intermediates/flashftc/project-spec.json"),
        };
        let ide_ok = build_ide_configs_check(Some(&proj), true);
        assert_eq!(ide_ok.status, CheckStatus::Ok);
        assert!(ide_ok.summary.contains("2 FlashFTC run configuration(s)"));

        let _ = fs::remove_dir_all(&tmp);
    }

    #[test]
    fn runtime_check_surfaces_active_warning_and_fix_hint() {
        let mut status = RuntimeStatus {
            protocol_version: 1,
            runtime_version: "0.1.0".into(),
            hot_loaded: false,
            generation_id: None,
            sha256: None,
            pending_generation_id: None,
            active_op_mode: Some("$Stop$Robot$".into()),
            op_mode_running: false,
            event_loop_bound: true,
            uptime_ms: 42_000,
            base_apk_update_time_ms: 0,
            base_apk_fingerprint: Some("6d558233eb120000".into()),
            loaded_op_modes: vec![],
            last_error: None,
            active_warning: Some(
                "FlashFTC hot-load error: Unsupported Content-Encoding: br".into(),
            ),
            delta_depth: 0,
            detected_dashboards: vec!["Panels".into(), "Pedro".into()],
        };

        let warn_chk = build_runtime_check(18345, &Ok(status.clone()), None);
        assert_eq!(warn_chk.status, CheckStatus::Warn);
        assert!(warn_chk.details.iter().any(|d| {
            d == "Active warning: FlashFTC hot-load error: Unsupported Content-Encoding: br"
        }));
        assert_eq!(
            warn_chk.fix_lines,
            vec!["Run 'flash' or 'flash clear' to clear the Driver Hub warning banner"]
        );

        let rendered = DoctorReport {
            checks: vec![warn_chk],
            elapsed_ms: 82,
        }
        .render(Style::plain());
        assert!(rendered.contains("[WARN] FlashFTC Runtime"));
        assert!(rendered.contains(
            "Active warning: FlashFTC hot-load error: Unsupported Content-Encoding: br"
        ));
        assert!(rendered.contains(
            "Fix: Run 'flash' or 'flash clear' to clear the Driver Hub warning banner"
        ));

        // Clearing active_warning restores [OK] status with no fix lines
        status.active_warning = None;
        let ok_chk = build_runtime_check(18345, &Ok(status), None);
        assert_eq!(ok_chk.status, CheckStatus::Ok);
        assert!(ok_chk.fix_lines.is_empty());
        assert!(!ok_chk.details.iter().any(|d| d.contains("Active warning")));
    }
}
