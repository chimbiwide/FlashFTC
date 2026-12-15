//! Zero-dependency CLI argument parser and command dispatcher for `flash`.

use std::fmt;
use std::fs;
use std::path::{Path, PathBuf};
use std::process::{Command, Stdio};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use crate::adb::{AdbClient, AdbError, ConnectionConfig, ConnectionMode, FlashHttpClient};
use crate::daemon::{
    discover_ftc_project, ensure_project_spec, format_dashboard_telemetry,
    format_deploy_summary_styled, format_warnings_block, DaemonClient, DaemonDeployRequest,
};
use crate::doctor;
use crate::protocol::{
    sha256_hex, DeployStatus, FlashManifest, RuntimeStatus, DEFAULT_HOT_RELOAD_PACKAGE,
    PROTOCOL_VERSION,
};
use crate::term::Style;
use crate::watch::{run_watch_loop, WatchOptions};

pub const CLI_VERSION: &str = env!("CARGO_PKG_VERSION");

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum CompressArg {
    Auto,
    True,
    False,
}

impl CompressArg {
    pub fn parse(value: &str) -> Result<Self, String> {
        match value.trim().to_ascii_lowercase().as_str() {
            "auto" | "" => Ok(CompressArg::Auto),
            "true" | "yes" | "1" | "gzip" | "on" => Ok(CompressArg::True),
            "false" | "no" | "0" | "raw" | "off" => Ok(CompressArg::False),
            other => Err(format!(
                "Invalid --compress value '{other}'. Expected one of: auto, true, false"
            )),
        }
    }

    pub fn as_ipc_str(&self) -> &'static str {
        match self {
            CompressArg::Auto => "AUTO",
            CompressArg::True => "true",
            CompressArg::False => "false",
        }
    }
}

#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct CommonOptions {
    pub mode: Option<ConnectionMode>,
    pub serial: Option<String>,
    pub host: Option<String>,
    pub port: Option<u16>,
    pub server_port: Option<u16>,
    pub no_auto_wifi: bool,
    pub prefer_wifi: bool,
    pub adb_path: Option<String>,
    pub adb_host: Option<String>,
    pub adb_port: Option<u16>,
    pub verbose: bool,
}

impl CommonOptions {
    pub fn to_connection_config(&self) -> ConnectionConfig {
        let mut cfg = ConnectionConfig::default();
        if let Some(m) = self.mode {
            cfg.mode = m;
        }
        if let Some(s) = &self.serial {
            cfg.serial = Some(s.clone());
        }
        if let Some(h) = &self.host {
            cfg.wifi_host = h.clone();
        }
        if let Some(p) = self.port {
            cfg.wifi_port = p;
        }
        if let Some(sp) = self.server_port {
            cfg.server_port = sp;
        }
        if self.no_auto_wifi {
            cfg.auto_connect_wifi = false;
        }
        if self.prefer_wifi {
            cfg.prefer_usb = false;
        }
        if let Some(p) = &self.adb_path {
            cfg.adb_path = Some(p.clone());
        }
        if let Some(h) = &self.adb_host {
            cfg.adb_host = h.clone();
        }
        if let Some(p) = self.adb_port {
            cfg.adb_port = p;
        }
        cfg
    }
}

#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct DeployOptions {
    pub project: Option<PathBuf>,
    pub dex_file: Option<PathBuf>,
    pub manifest_file: Option<PathBuf>,
    pub packages: Option<String>,
    pub full: bool,
    pub force_stop: bool,
    pub force_reload: bool,
    pub compress: Option<CompressArg>,
    pub toast: Option<bool>,
    pub common: CommonOptions,
}

impl DeployOptions {
    pub fn to_daemon_request(&self) -> DaemonDeployRequest {
        DaemonDeployRequest {
            project_dir: String::new(),
            spec_path: String::new(),
            mode: self
                .common
                .mode
                .map(|m| m.as_str().to_owned())
                .unwrap_or_default(),
            serial: self.common.serial.clone().unwrap_or_default(),
            wifi_host: self.common.host.clone().unwrap_or_default(),
            wifi_port: self.common.port.unwrap_or(0),
            server_port: self.common.server_port.unwrap_or(0),
            force_full: self.full,
            force_stop: self.force_stop,
            force_reload: self.force_reload,
            compress: self
                .compress
                .as_ref()
                .map(|c| c.as_ipc_str().to_owned())
                .unwrap_or_default(),
            toast: self.toast,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum DaemonSubcommand {
    Status,
    Start,
    Stop,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum CommandAction {
    Help,
    Version,
    Deploy(DeployOptions),
    Watch {
        deploy: DeployOptions,
        interval_ms: u64,
        debounce_ms: u64,
        no_initial: bool,
    },
    Doctor {
        project: Option<PathBuf>,
        common: CommonOptions,
    },
    InitIde {
        project: Option<PathBuf>,
        overwrite: bool,
        verbose: bool,
    },
    Devices(CommonOptions),
    Status {
        common: CommonOptions,
        full_inspect: bool,
    },
    Ping(CommonOptions),
    Bench {
        common: CommonOptions,
        iterations: usize,
        warmup: usize,
    },
    Wifi {
        common: CommonOptions,
        bootstrap: bool,
        disconnect: bool,
    },
    Clear {
        common: CommonOptions,
        no_toast: bool,
    },
    Daemon {
        subcommand: DaemonSubcommand,
        verbose: bool,
    },
}

pub fn parse_args(args: &[String]) -> Result<CommandAction, String> {
    if args.is_empty() {
        return Ok(CommandAction::Deploy(DeployOptions::default()));
    }

    let first = args[0].as_str();
    if matches!(first, "-h" | "--help" | "help") {
        return Ok(CommandAction::Help);
    }
    if matches!(first, "-V" | "--version" | "version") {
        return Ok(CommandAction::Version);
    }

    // If first token starts with '-', treat as `flash deploy <flags...>`
    if first.starts_with('-') {
        return parse_deploy_args(args);
    }

    let rest = &args[1..];
    if rest.iter().any(|a| a == "-h" || a == "--help") {
        return Ok(CommandAction::Help);
    }

    match first.to_ascii_lowercase().as_str() {
        "deploy" => parse_deploy_args(rest),
        "watch" => parse_watch_args(rest),
        "doctor" => parse_doctor_args(rest),
        "init-ide" => parse_init_ide_args(rest),
        "devices" => Ok(CommandAction::Devices(parse_common_only(rest)?)),
        "status" => parse_status_args(rest),
        "ping" => Ok(CommandAction::Ping(parse_common_only(rest)?)),
        "bench" => parse_bench_args(rest),
        "wifi" => parse_wifi_args(rest),
        "clear" => parse_clear_args(rest),
        "daemon" => parse_daemon_args(rest),
        other => {
            if other.ends_with(".dex") {
                return parse_deploy_args(args);
            }
            Err(format!(
                "Unknown command '{other}'. Run 'flash --help' for usage."
            ))
        }
    }
}

fn split_flag(arg: &str) -> (&str, Option<&str>) {
    if let Some((k, v)) = arg.split_once('=') {
        (k, Some(v))
    } else {
        (arg, None)
    }
}

fn next_value<'a>(
    flag: &str,
    inline: Option<&'a str>,
    args: &'a [String],
    idx: &mut usize,
) -> Result<&'a str, String> {
    if let Some(v) = inline {
        return Ok(v);
    }
    *idx += 1;
    args.get(*idx)
        .map(String::as_str)
        .ok_or_else(|| format!("Option '{flag}' requires a value."))
}

fn try_parse_common_flag(
    flag: &str,
    inline: Option<&str>,
    args: &[String],
    idx: &mut usize,
    common: &mut CommonOptions,
) -> Result<bool, String> {
    match flag {
        "--mode" => {
            let v = next_value(flag, inline, args, idx)?;
            common.mode = Some(ConnectionMode::parse(v)?);
            Ok(true)
        }
        "--serial" => {
            let v = next_value(flag, inline, args, idx)?;
            common.serial = Some(v.to_owned());
            if common.mode.is_none() {
                common.mode = Some(ConnectionMode::Serial);
            }
            Ok(true)
        }
        "--host" => {
            let v = next_value(flag, inline, args, idx)?;
            common.host = Some(v.to_owned());
            Ok(true)
        }
        "--port" => {
            let v = next_value(flag, inline, args, idx)?;
            let p = v
                .parse::<u16>()
                .map_err(|_| format!("Invalid --port value '{v}'"))?;
            common.port = Some(p);
            Ok(true)
        }
        "--server-port" => {
            let v = next_value(flag, inline, args, idx)?;
            let p = v
                .parse::<u16>()
                .map_err(|_| format!("Invalid --server-port value '{v}'"))?;
            common.server_port = Some(p);
            Ok(true)
        }
        "--no-auto-wifi" => {
            common.no_auto_wifi = true;
            Ok(true)
        }
        "--prefer-wifi" => {
            common.prefer_wifi = true;
            Ok(true)
        }
        "--adb" => {
            let v = next_value(flag, inline, args, idx)?;
            common.adb_path = Some(v.to_owned());
            Ok(true)
        }
        "--adb-host" => {
            let v = next_value(flag, inline, args, idx)?;
            common.adb_host = Some(v.to_owned());
            Ok(true)
        }
        "--adb-port" => {
            let v = next_value(flag, inline, args, idx)?;
            let p = v
                .parse::<u16>()
                .map_err(|_| format!("Invalid --adb-port value '{v}'"))?;
            common.adb_port = Some(p);
            Ok(true)
        }
        "--verbose" | "-v" => {
            common.verbose = true;
            Ok(true)
        }
        _ => Ok(false),
    }
}

fn parse_common_only(args: &[String]) -> Result<CommonOptions, String> {
    let mut common = CommonOptions::default();
    let mut i = 0;
    while i < args.len() {
        let (flag, inline) = split_flag(&args[i]);
        if !try_parse_common_flag(flag, inline, args, &mut i, &mut common)? {
            return Err(format!("Unknown argument '{flag}'."));
        }
        i += 1;
    }
    Ok(common)
}

fn parse_deploy_args(args: &[String]) -> Result<CommandAction, String> {
    let opts = parse_deploy_options(args, false)?;
    Ok(CommandAction::Deploy(opts.0))
}

fn parse_watch_args(args: &[String]) -> Result<CommandAction, String> {
    let (deploy, interval_ms, debounce_ms, no_initial) = parse_deploy_options(args, true)?;
    Ok(CommandAction::Watch {
        deploy,
        interval_ms,
        debounce_ms,
        no_initial,
    })
}

fn parse_deploy_options(
    args: &[String],
    allow_watch_flags: bool,
) -> Result<(DeployOptions, u64, u64, bool), String> {
    let mut opts = DeployOptions::default();
    let mut interval_ms: u64 = 50;
    let mut debounce_ms: u64 = 30;
    let mut no_initial = false;

    let mut i = 0;
    while i < args.len() {
        let raw = &args[i];
        if !raw.starts_with('-') {
            if opts.dex_file.is_none() && raw.ends_with(".dex") {
                opts.dex_file = Some(PathBuf::from(raw));
                i += 1;
                continue;
            }
            if opts.project.is_none() {
                opts.project = Some(PathBuf::from(raw));
                i += 1;
                continue;
            }
            return Err(format!("Unexpected positional argument '{raw}'."));
        }

        let (flag, inline) = split_flag(raw);
        if try_parse_common_flag(flag, inline, args, &mut i, &mut opts.common)? {
            i += 1;
            continue;
        }

        match flag {
            "--project" | "-p" => {
                let v = next_value(flag, inline, args, &mut i)?;
                opts.project = Some(PathBuf::from(v));
            }
            "--manifest" => {
                let v = next_value(flag, inline, args, &mut i)?;
                opts.manifest_file = Some(PathBuf::from(v));
            }
            "--packages" => {
                let v = next_value(flag, inline, args, &mut i)?;
                opts.packages = Some(v.to_owned());
            }
            "--full" => opts.full = true,
            "--force-stop" => opts.force_stop = true,
            "--force" => opts.force_reload = true,
            "--compress" => {
                if let Some(v) = inline {
                    opts.compress = Some(CompressArg::parse(v)?);
                } else if let Some(next) = args.get(i + 1) {
                    if !next.starts_with('-') && CompressArg::parse(next).is_ok() {
                        i += 1;
                        opts.compress = Some(CompressArg::parse(next)?);
                    } else {
                        opts.compress = Some(CompressArg::True);
                    }
                } else {
                    opts.compress = Some(CompressArg::True);
                }
            }
            "--no-compress" => opts.compress = Some(CompressArg::False),
            "--no-toast" => opts.toast = Some(false),
            "--toast" => opts.toast = Some(true),
            "--interval-ms" if allow_watch_flags => {
                let v = next_value(flag, inline, args, &mut i)?;
                interval_ms = v
                    .parse::<u64>()
                    .map_err(|_| format!("Invalid --interval-ms value '{v}'"))?;
            }
            "--debounce-ms" if allow_watch_flags => {
                let v = next_value(flag, inline, args, &mut i)?;
                debounce_ms = v
                    .parse::<u64>()
                    .map_err(|_| format!("Invalid --debounce-ms value '{v}'"))?;
            }
            "--no-initial" if allow_watch_flags => no_initial = true,
            other => return Err(format!("Unknown option '{other}'.")),
        }
        i += 1;
    }

    Ok((opts, interval_ms, debounce_ms, no_initial))
}

fn parse_doctor_args(args: &[String]) -> Result<CommandAction, String> {
    let mut common = CommonOptions::default();
    let mut project: Option<PathBuf> = None;
    let mut i = 0;
    while i < args.len() {
        let raw = &args[i];
        if !raw.starts_with('-') {
            if project.is_none() {
                project = Some(PathBuf::from(raw));
                i += 1;
                continue;
            }
            return Err(format!("Unexpected positional argument '{raw}' for 'doctor'."));
        }
        let (flag, inline) = split_flag(raw);
        if try_parse_common_flag(flag, inline, args, &mut i, &mut common)? {
            i += 1;
            continue;
        }
        match flag {
            "--project" | "-p" => {
                let v = next_value(flag, inline, args, &mut i)?;
                project = Some(PathBuf::from(v));
            }
            other => return Err(format!("Unknown option '{other}' for 'doctor'.")),
        }
        i += 1;
    }
    Ok(CommandAction::Doctor { project, common })
}

fn parse_init_ide_args(args: &[String]) -> Result<CommandAction, String> {
    let mut project: Option<PathBuf> = None;
    let mut overwrite = false;
    let mut verbose = false;
    let mut i = 0;
    while i < args.len() {
        let raw = &args[i];
        if !raw.starts_with('-') {
            if project.is_none() {
                project = Some(PathBuf::from(raw));
                i += 1;
                continue;
            }
            return Err(format!(
                "Unexpected positional argument '{raw}' for 'init-ide'."
            ));
        }
        let (flag, inline) = split_flag(raw);
        match flag {
            "--project" | "-p" => {
                let v = next_value(flag, inline, args, &mut i)?;
                project = Some(PathBuf::from(v));
            }
            "--overwrite" => overwrite = true,
            "--verbose" | "-v" => verbose = true,
            other => return Err(format!("Unknown option '{other}' for 'init-ide'.")),
        }
        i += 1;
    }
    Ok(CommandAction::InitIde {
        project,
        overwrite,
        verbose,
    })
}

fn parse_clear_args(args: &[String]) -> Result<CommandAction, String> {
    let mut common = CommonOptions::default();
    let mut no_toast = false;
    let mut i = 0;
    while i < args.len() {
        let (flag, inline) = split_flag(&args[i]);
        if try_parse_common_flag(flag, inline, args, &mut i, &mut common)? {
            i += 1;
            continue;
        }
        match flag {
            "--no-toast" => no_toast = true,
            "--toast" => no_toast = false,
            other => return Err(format!("Unknown option '{other}' for 'clear'.")),
        }
        i += 1;
    }
    Ok(CommandAction::Clear { common, no_toast })
}

fn parse_status_args(args: &[String]) -> Result<CommandAction, String> {
    let mut common = CommonOptions::default();
    let mut full_inspect = false;
    let mut i = 0;
    while i < args.len() {
        let (flag, inline) = split_flag(&args[i]);
        if try_parse_common_flag(flag, inline, args, &mut i, &mut common)? {
            i += 1;
            continue;
        }
        match flag {
            "--full" | "--inspect" => full_inspect = true,
            other => return Err(format!("Unknown option '{other}' for 'status'.")),
        }
        i += 1;
    }
    Ok(CommandAction::Status {
        common,
        full_inspect,
    })
}

fn parse_bench_args(args: &[String]) -> Result<CommandAction, String> {
    let mut common = CommonOptions::default();
    let mut iterations: usize = 10;
    let mut warmup: usize = 2;
    let mut i = 0;
    while i < args.len() {
        let (flag, inline) = split_flag(&args[i]);
        if try_parse_common_flag(flag, inline, args, &mut i, &mut common)? {
            i += 1;
            continue;
        }
        match flag {
            "--iterations" | "-n" => {
                let v = next_value(flag, inline, args, &mut i)?;
                iterations = v
                    .parse::<usize>()
                    .ok()
                    .filter(|&n| n >= 1)
                    .ok_or_else(|| format!("Invalid --iterations value '{v}' (must be >= 1)"))?;
            }
            "--warmup" => {
                let v = next_value(flag, inline, args, &mut i)?;
                warmup = v
                    .parse::<usize>()
                    .map_err(|_| format!("Invalid --warmup value '{v}'"))?;
            }
            other => return Err(format!("Unknown option '{other}' for 'bench'.")),
        }
        i += 1;
    }
    Ok(CommandAction::Bench {
        common,
        iterations,
        warmup,
    })
}

fn parse_wifi_args(args: &[String]) -> Result<CommandAction, String> {
    let mut common = CommonOptions::default();
    let mut bootstrap = false;
    let mut disconnect = false;
    let mut i = 0;
    while i < args.len() {
        let (flag, inline) = split_flag(&args[i]);
        if try_parse_common_flag(flag, inline, args, &mut i, &mut common)? {
            i += 1;
            continue;
        }
        match flag {
            "--bootstrap" => bootstrap = true,
            "--disconnect" => disconnect = true,
            other => return Err(format!("Unknown option '{other}' for 'wifi'.")),
        }
        i += 1;
    }
    Ok(CommandAction::Wifi {
        common,
        bootstrap,
        disconnect,
    })
}

fn parse_daemon_args(args: &[String]) -> Result<CommandAction, String> {
    let mut subcommand: Option<DaemonSubcommand> = None;
    let mut verbose = false;
    for arg in args {
        match arg.as_str() {
            "status" => subcommand = Some(DaemonSubcommand::Status),
            "start" => subcommand = Some(DaemonSubcommand::Start),
            "stop" => subcommand = Some(DaemonSubcommand::Stop),
            "--verbose" | "-v" => verbose = true,
            other => {
                return Err(format!(
                    "Unknown daemon subcommand '{other}'. Expected: status | start | stop"
                ));
            }
        }
    }
    let subcommand = subcommand.unwrap_or(DaemonSubcommand::Status);
    Ok(CommandAction::Daemon {
        subcommand,
        verbose,
    })
}

#[derive(Debug)]
pub struct CliError {
    pub message: String,
    pub details: Option<String>,
}

impl CliError {
    pub fn new(message: impl Into<String>) -> Self {
        Self {
            message: message.into(),
            details: None,
        }
    }
}

impl fmt::Display for CliError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(&self.message)
    }
}

impl From<AdbError> for CliError {
    fn from(e: AdbError) -> Self {
        CliError::new(e.to_string())
    }
}

impl From<String> for CliError {
    fn from(s: String) -> Self {
        CliError::new(s)
    }
}

pub fn run(args: &[String]) -> Result<(), CliError> {
    let action = parse_args(args)?;
    match action {
        CommandAction::Help => {
            print_usage();
            Ok(())
        }
        CommandAction::Version => {
            println!("flash {CLI_VERSION} (FlashFTC native Rust CLI)");
            Ok(())
        }
        CommandAction::Deploy(opts) => cmd_deploy(&opts),
        CommandAction::Watch {
            deploy,
            interval_ms,
            debounce_ms,
            no_initial,
        } => cmd_watch(&deploy, interval_ms, debounce_ms, no_initial),
        CommandAction::Doctor { project, common } => cmd_doctor(project.as_deref(), &common),
        CommandAction::InitIde {
            project,
            overwrite,
            verbose,
        } => cmd_init_ide(project.as_deref(), overwrite, verbose),
        CommandAction::Devices(common) => cmd_devices(&common),
        CommandAction::Status {
            common,
            full_inspect,
        } => cmd_status(&common, full_inspect),
        CommandAction::Ping(common) => cmd_ping(&common),
        CommandAction::Bench {
            common,
            iterations,
            warmup,
        } => cmd_bench(&common, iterations, warmup),
        CommandAction::Wifi {
            common,
            bootstrap,
            disconnect,
        } => cmd_wifi(&common, bootstrap, disconnect),
        CommandAction::Clear { common, no_toast } => cmd_clear(&common, no_toast),
        CommandAction::Daemon {
            subcommand,
            verbose,
        } => cmd_daemon(subcommand, verbose),
    }
}

fn cmd_doctor(project: Option<&Path>, common: &CommonOptions) -> Result<(), CliError> {
    let cfg = common.to_connection_config();
    let report = doctor::run_doctor(&cfg, project, common.verbose);
    print!("{}", report.render(Style::detect_stdout()));
    Ok(())
}

fn cmd_init_ide(project: Option<&Path>, overwrite: bool, verbose: bool) -> Result<(), CliError> {
    let proj = discover_ftc_project(project).map_err(|e| CliError {
        message: e.message,
        details: e.details,
    })?;
    let gradlew = if cfg!(windows) {
        proj.root_dir.join("gradlew.bat")
    } else {
        proj.root_dir.join("gradlew")
    };
    if !gradlew.is_file() {
        return Err(CliError::new(format!(
            "Gradle wrapper '{}' was not found in '{}'.",
            gradlew.display(),
            proj.root_dir.display()
        )));
    }
    let task = format!("{}:flashInitIde", proj.module_path);
    let style = Style::detect_stdout();
    println!(
        "{} Generating Android Studio Run Configurations ({task})...",
        style.bold("FlashFTC")
    );

    let mut cmd = Command::new(&gradlew);
    cmd.current_dir(&proj.root_dir)
        .arg(&task)
        .arg("--configuration-cache")
        .stdin(Stdio::null())
        .stdout(Stdio::inherit())
        .stderr(Stdio::inherit());
    if overwrite {
        cmd.arg("-Pflash.overwriteIde=true");
    }
    if verbose {
        cmd.arg("--info");
    }
    let status = cmd.status().map_err(|e| {
        CliError::new(format!("Failed executing '{}': {e}", gradlew.display()))
    })?;
    if !status.success() {
        return Err(CliError::new(format!(
            "Gradle task '{task}' failed ({status})."
        )));
    }
    Ok(())
}

fn cmd_devices(common: &CommonOptions) -> Result<(), CliError> {
    let cfg = common.to_connection_config();
    let adb = AdbClient::from_config(&cfg);
    let devices = adb.list_devices()?;
    if devices.is_empty() {
        println!("No ADB devices connected.");
        return Ok(());
    }
    println!("Connected ADB devices ({}):", devices.len());
    for d in &devices {
        let hub_tag = if d.is_control_hub() {
            " [Control Hub]"
        } else {
            ""
        };
        println!("  {}  state={}{hub_tag}", d.display_name(), d.state);
    }
    Ok(())
}

fn cmd_ping(common: &CommonOptions) -> Result<(), CliError> {
    let cfg = common.to_connection_config();
    let adb = AdbClient::from_config(&cfg);
    let t_total = Instant::now();
    let target = adb.resolve_target(&cfg)?;
    let http = FlashHttpClient::new(adb, cfg.server_port);
    let t_ping = Instant::now();
    match http.ping_strict(&target.serial) {
        Ok(_) => {
            let ping_ms = t_ping.elapsed().as_secs_f64() * 1000.0;
            let total_ms = t_total.elapsed().as_secs_f64() * 1000.0;
            let style = Style::detect_stdout();
            println!(
                "FlashFTC {} [{}] - ping {ping_ms:.2}ms (total {total_ms:.2}ms)",
                style.bold_green("ONLINE"),
                style.cyan(&target.display_name())
            );
            Ok(())
        }
        Err(AdbError::ServerUnreachable { .. } | AdbError::DeviceTcpUnreachable { .. }) => {
            Err(CliError::new(format!(
                "FlashFTC runtime server NOT REACHABLE on loopback:{} of {}",
                cfg.server_port,
                target.display_name()
            )))
        }
        Err(e) => Err(e.into()),
    }
}

fn cmd_status(common: &CommonOptions, full_inspect: bool) -> Result<(), CliError> {
    let cfg = common.to_connection_config();
    let adb = AdbClient::from_config(&cfg);
    let target = adb.resolve_target(&cfg)?;
    let http = FlashHttpClient::new(adb.clone(), cfg.server_port);

    println!("Target:       {}", target.display_name());

    let status_res = http.get_status(&target.serial);
    if full_inspect || common.verbose || status_res.is_err() {
        if let Ok(hub) = adb.inspect_hub(&target) {
            println!(
                "Android:      {} (API {}, {})",
                hub.android_release, hub.sdk_int, hub.cpu_abi
            );
            println!(
                "Wi-Fi ADB:    {}:{}",
                hub.wlan_ip.as_deref().unwrap_or("n/a"),
                hub.adb_tcp_port.unwrap_or(cfg.wifi_port)
            );
            let pid_str = hub
                .robot_controller_pid
                .map(|p| p.to_string())
                .unwrap_or_else(|| "none".to_owned());
            println!(
                "RC App:       installed={}, running={} (pid={pid_str})",
                hub.robot_controller_installed, hub.robot_controller_running
            );
        }
    }

    let status = match status_res {
        Ok(s) => s,
        Err(AdbError::ServerUnreachable { .. } | AdbError::DeviceTcpUnreachable { .. }) => {
            let style = Style::detect_stdout();
            println!(
                "FlashFTC:     {} on loopback:{}",
                style.bold_red("NOT REACHABLE"),
                cfg.server_port
            );
            return Ok(());
        }
        Err(e) => return Err(e.into()),
    };

    let style = Style::detect_stdout();
    print!("{}", format_runtime_status(&status, style));
    Ok(())
}

/// Formats the runtime portion of `flash status` output (plain ASCII or ANSI styled).
pub fn format_runtime_status(status: &RuntimeStatus, style: Style) -> String {
    let mut out = String::new();
    out.push_str(&format!(
        "FlashFTC:     {} (v{}, uptime={}s)\n",
        style.bold_green("ONLINE"),
        status.runtime_version,
        status.uptime_ms / 1000
    ));
    let fp_short: String = status
        .base_apk_fingerprint
        .as_deref()
        .map(|s| s.chars().take(12).collect())
        .unwrap_or_else(|| "n/a".to_owned());
    out.push_str(&format!("Base APK:     fp={fp_short}\n"));

    let sha_short: String = status
        .sha256
        .as_deref()
        .map(|s| s.chars().take(12).collect())
        .unwrap_or_else(|| "-".to_owned());
    let delta_tag = if status.delta_depth > 0 {
        format!(", deltaDepth={}", status.delta_depth)
    } else {
        String::new()
    };
    out.push_str(&format!(
        "Hot-Loaded:   {} (gen={}, sha={sha_short}{delta_tag})\n",
        status.hot_loaded,
        status.generation_id.as_deref().unwrap_or("base-apk"),
    ));
    out.push_str(&format!(
        "OpMode:       active={} (running={}, pending={})\n",
        status.active_op_mode.as_deref().unwrap_or("none"),
        status.op_mode_running,
        status.pending_generation_id.as_deref().unwrap_or("none"),
    ));
    if !status.detected_dashboards.is_empty() {
        out.push_str(&format!(
            "Dashboards:   {}\n",
            status.detected_dashboards.join(", ")
        ));
    }
    if let Some(warning) = status
        .active_warning
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
    {
        out.push_str(&format!(
            "Warning:      {} {}\n",
            style.bold_yellow(warning),
            style.dim("(run 'flash' or 'flash clear' to clear)")
        ));
    }
    if !status.loaded_op_modes.is_empty() {
        out.push_str(&format!(
            "Loaded OpModes ({}):\n",
            status.loaded_op_modes.len()
        ));
        for op in &status.loaded_op_modes {
            let trans = op
                .auto_transition
                .as_deref()
                .map(|t| format!(" -> {t}"))
                .unwrap_or_default();
            out.push_str(&format!(
                "  [{}] {} ({}){trans}\n",
                op.flavor, op.name, op.group
            ));
        }
    }
    out
}

fn cmd_wifi(common: &CommonOptions, bootstrap: bool, disconnect: bool) -> Result<(), CliError> {
    let cfg = common.to_connection_config();
    let adb = AdbClient::from_config(&cfg);
    if disconnect {
        let msg = adb.disconnect_wifi(Some(&cfg.wifi_address()))?;
        println!("{msg}");
        return Ok(());
    }
    if bootstrap {
        let (addr, dev) = adb.enable_wifi_adb_from_usb(cfg.serial.as_deref(), cfg.wifi_port, true)?;
        if let Some(d) = dev {
            println!("Wi-Fi ADB bootstrapped and connected: {}", d.display_name());
        } else {
            println!(
                "TCP/IP ADB enabled on {addr} via USB. Join the Control Hub Wi-Fi and run 'flash wifi'."
            );
        }
        return Ok(());
    }
    let mut wifi_cfg = cfg.clone();
    wifi_cfg.mode = ConnectionMode::Wifi;
    let dev = adb.resolve_target(&wifi_cfg)?;
    println!("Connected over Wi-Fi ADB: {}", dev.display_name());
    Ok(())
}

fn cmd_clear(common: &CommonOptions, no_toast: bool) -> Result<(), CliError> {
    let cfg = common.to_connection_config();
    let adb = AdbClient::from_config(&cfg);
    let target = adb.resolve_target(&cfg)?;
    let http = FlashHttpClient::new(adb, cfg.server_port);
    let style = Style::detect_stdout();

    let _ = http.clear_staged(&target.serial);
    match http.clear_with_options(&target.serial, !no_toast) {
        Ok(res) => {
            println!(
                "FlashFTC Clear [{}] -> {}: {}",
                style.cyan(&target.display_name()),
                style.bold_green(res.status.as_str()),
                res.message
            );
            Ok(())
        }
        Err(AdbError::ServerUnreachable { .. } | AdbError::DeviceTcpUnreachable { .. }) => {
            println!(
                "FlashFTC Clear [{}] -> Cleared staged payload (runtime server not running).",
                style.cyan(&target.display_name())
            );
            Ok(())
        }
        Err(e) => Err(e.into()),
    }
}

#[derive(Debug, Clone, Copy)]
pub struct LatencyStats {
    pub min_ms: f64,
    pub p50_ms: f64,
    pub p95_ms: f64,
    pub max_ms: f64,
    pub avg_ms: f64,
}

pub fn compute_latency_stats(samples_ms: &[f64]) -> LatencyStats {
    if samples_ms.is_empty() {
        return LatencyStats {
            min_ms: 0.0,
            p50_ms: 0.0,
            p95_ms: 0.0,
            max_ms: 0.0,
            avg_ms: 0.0,
        };
    }
    let mut sorted = samples_ms.to_vec();
    sorted.sort_by(|a, b| a.total_cmp(b));
    let n = sorted.len();
    let min_ms = sorted[0];
    let max_ms = sorted[n - 1];
    let avg_ms = sorted.iter().sum::<f64>() / (n as f64);
    let p50_ms = if n % 2 == 1 {
        sorted[n / 2]
    } else {
        (sorted[n / 2 - 1] + sorted[n / 2]) / 2.0
    };
    let p95_idx = (((0.95 * n as f64).ceil() as usize).saturating_sub(1)).min(n - 1);
    let p95_ms = sorted[p95_idx];
    LatencyStats {
        min_ms,
        p50_ms,
        p95_ms,
        max_ms,
        avg_ms,
    }
}

fn print_bench_row(label: &str, stats: LatencyStats) {
    println!(
        "  {:<32} {:>6.2}ms {:>6.2}ms {:>6.2}ms {:>6.2}ms {:>6.2}ms",
        label, stats.min_ms, stats.p50_ms, stats.p95_ms, stats.max_ms, stats.avg_ms
    );
}

fn run_bench_series<F>(label: &str, iterations: usize, warmup: usize, mut f: F) -> bool
where
    F: FnMut() -> Result<(), AdbError>,
{
    for _ in 0..warmup {
        if let Err(e) = f() {
            println!("  {:<32} ERROR ({e})", label);
            return false;
        }
    }
    let mut samples = Vec::with_capacity(iterations);
    for _ in 0..iterations {
        let t0 = Instant::now();
        if let Err(e) = f() {
            println!("  {:<32} ERROR ({e})", label);
            return false;
        }
        samples.push(t0.elapsed().as_secs_f64() * 1000.0);
    }
    print_bench_row(label, compute_latency_stats(&samples));
    true
}

fn cmd_bench(common: &CommonOptions, iterations: usize, warmup: usize) -> Result<(), CliError> {
    let cfg = common.to_connection_config();
    let adb = AdbClient::from_config(&cfg);
    let target = adb.resolve_target(&cfg)?;
    let http = FlashHttpClient::new(adb.clone(), cfg.server_port);

    println!("FlashFTC Native Transport Benchmark [{}]", target.display_name());
    println!(
        "   Iterations: {iterations} (warmup: {warmup}, serverPort: {})",
        cfg.server_port
    );
    println!();
    println!(
        "  {:<32} {:>8} {:>8} {:>8} {:>8} {:>8}",
        "Operation", "min", "p50", "p95", "max", "avg"
    );
    println!("  {}", "-".repeat(76));

    run_bench_series("ADB host:version", iterations, warmup, || {
        adb.server_version().map(|_| ())
    });
    run_bench_series("ADB host:devices-l", iterations, warmup, || {
        adb.list_devices().map(|_| ())
    });
    run_bench_series("ADB shell:true", iterations, warmup, || {
        adb.shell(&target.serial, "true").map(|_| ())
    });

    let online = run_bench_series("GET /flash/ping (new tunnel)", iterations, warmup, || {
        http.ping_strict(&target.serial).map(|_| ())
    });

    if online {
        let mut tunnel = http.open_keep_alive_tunnel(&target.serial);
        run_bench_series("GET /flash/ping (keep-alive)", iterations, warmup, || {
            tunnel.ping_strict().map(|_| ())
        });
        run_bench_series("GET /flash/status (keep-alive)", iterations, warmup, || {
            tunnel.get_status().map(|_| ())
        });
    }
    println!();
    Ok(())
}

fn cmd_daemon(subcommand: DaemonSubcommand, _verbose: bool) -> Result<(), CliError> {
    let client = DaemonClient::default();
    let style = Style::detect_stdout();
    match subcommand {
        DaemonSubcommand::Status => match client.status("") {
            Ok(st) => {
                println!(
                    "flashd {} (pid={}, v{}, uptime={}s, idle={}s/{}s)",
                    style.bold_green("RUNNING"),
                    st.pid,
                    st.version,
                    st.uptime_ms / 1000,
                    st.idle_ms / 1000,
                    st.idle_timeout_ms / 1000,
                );
                println!("   Socket:   {}", st.socket_path);
                println!("   Sessions: {}", st.sessions_count);
                for s in &st.sessions {
                    println!(
                        "     - {} (gen={}, deltaDepth={})",
                        s.project_dir,
                        s.active_generation_id.as_deref().unwrap_or("none"),
                        s.delta_depth
                    );
                }
                Ok(())
            }
            Err(_) => {
                println!(
                    "flashd {} (socket: {})",
                    style.yellow("STOPPED"),
                    client.socket_path.display()
                );
                Ok(())
            }
        },
        DaemonSubcommand::Start => {
            let t0 = Instant::now();
            let pong = client.ensure_running().map_err(|e| CliError {
                message: e.message,
                details: e.details,
            })?;
            println!(
                "flashd {} (pid={}, v{}, ready in {}ms, socket={})",
                style.bold_green("RUNNING"),
                pong.pid,
                pong.version,
                t0.elapsed().as_millis(),
                client.socket_path.display()
            );
            Ok(())
        }
        DaemonSubcommand::Stop => match client.stop() {
            Ok(msg) => {
                println!("{msg}");
                Ok(())
            }
            Err(_) => {
                println!("flashd is not running.");
                Ok(())
            }
        },
    }
}

fn cmd_deploy(opts: &DeployOptions) -> Result<(), CliError> {
    if let Some(dex_path) = &opts.dex_file {
        return cmd_deploy_raw_dex(opts, dex_path);
    }

    let t0 = Instant::now();
    let project = discover_ftc_project(opts.project.as_deref()).map_err(|e| CliError {
        message: e.message,
        details: e.details,
    })?;
    let spec_path = ensure_project_spec(&project, opts.common.verbose).map_err(|e| CliError {
        message: e.message,
        details: e.details,
    })?;

    let daemon = DaemonClient::default();
    daemon.ensure_running().map_err(|e| CliError {
        message: e.message,
        details: e.details,
    })?;

    let mut req = opts.to_daemon_request();
    req.project_dir = project.module_dir.display().to_string();
    req.spec_path = spec_path.display().to_string();

    let resp = daemon.deploy(&req).map_err(|e| CliError {
        message: e.message,
        details: e.details,
    })?;
    let wall_ms = t0.elapsed().as_millis() as u64;

    if resp.ok {
        let style = Style::detect_stdout();
        println!("{}", format_deploy_summary_styled(&resp, wall_ms, style));
        if let Some(warn_block) = format_warnings_block(&resp.warnings, &project.module_path, style) {
            println!("{warn_block}");
        }
        if opts.common.verbose {
            if !resp.compiled_files.is_empty() {
                println!("   {}", style.dim(&format!("compiled: {}", resp.compiled_files.join(", "))));
            }
            if let Some(dr) = &resp.deploy_result {
                let dash_extra = format_dashboard_telemetry(
                    dr.dashboard_refresh_ms,
                    &dr.refreshed_dashboards,
                )
                .map(|d| format!(" {d}"))
                .unwrap_or_default();
                println!(
                    "   {}",
                    style.dim(&format!(
                        "hub detail: write={}ms cl={}ms scan={}ms swap={}ms notify={}ms{dash_extra} (depth={}, wall={}ms)",
                        dr.dex_write_ms,
                        dr.class_loader_ms,
                        dr.scan_ms,
                        dr.swap_ms,
                        dr.notify_ms,
                        dr.delta_depth,
                        wall_ms,
                    ))
                );
            }
        }
        Ok(())
    } else {
        let msg = resp
            .error
            .as_deref()
            .filter(|s| !s.is_empty())
            .unwrap_or(&resp.message);
        let code_tag = resp
            .error_code
            .as_deref()
            .map(|c| format!("[{c}] "))
            .unwrap_or_default();
        Err(CliError {
            message: format!("{code_tag}{msg}"),
            details: resp.error_details,
        })
    }
}

fn cmd_deploy_raw_dex(opts: &DeployOptions, dex_path: &Path) -> Result<(), CliError> {
    let dex_bytes = fs::read(dex_path)
        .map_err(|e| CliError::new(format!("Could not read DEX '{}': {e}", dex_path.display())))?;

    let manifest_path = opts.manifest_file.clone().or_else(|| {
        dex_path
            .parent()
            .map(|p| p.join("manifest.json"))
            .filter(|p| p.is_file())
    });

    let manifest = if let Some(mp) = manifest_path {
        let raw = fs::read_to_string(&mp).map_err(|e| {
            CliError::new(format!("Could not read manifest '{}': {e}", mp.display()))
        })?;
        FlashManifest::from_json(&raw).map_err(CliError::new)?
    } else {
        let packages: Vec<String> = opts
            .packages
            .as_deref()
            .map(|s| {
                s.split(',')
                    .map(|p| p.trim().to_owned())
                    .filter(|p| !p.is_empty())
                    .collect()
            })
            .filter(|v: &Vec<String>| !v.is_empty())
            .unwrap_or_else(|| vec![DEFAULT_HOT_RELOAD_PACKAGE.to_owned()]);
        let sha = sha256_hex(&dex_bytes);
        let now_ms = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map(|d| d.as_millis() as i64)
            .unwrap_or(0);
        FlashManifest {
            protocol_version: PROTOCOL_VERSION,
            generation_id: format!("native-{now_ms}-{}", &sha[..8]),
            sha256: sha,
            dex_size_bytes: dex_bytes.len() as u64,
            class_count: 0,
            build_timestamp_ms: now_ms,
            hot_reload_packages: packages,
            pinned_classes: vec![],
            pinned_packages: vec![],
            source_module: ":TeamCode".to_owned(),
            op_mode_classes: vec![],
            registrar_classes: vec![],
            before_reload_classes: vec![],
            after_reload_classes: vec![],
            hardware_classes: vec![],
            pre_indexed: false,
            delta_base_generation_id: None,
            delta_base_sha256: None,
            delta_depth: 0,
            delta_class_count: 0,
            panels_config_classes: vec![],
            pedro_tuner_classes: vec![],
            ftc_dashboard_config_classes: vec![],
        }
    };

    let cfg = opts.common.to_connection_config();
    let adb = AdbClient::from_config(&cfg);
    let target = adb.resolve_target(&cfg)?;
    let http = FlashHttpClient::new(adb, cfg.server_port);

    let t0 = Instant::now();
    let res = http.deploy_with_options(
        &target.serial,
        &manifest,
        &dex_bytes,
        opts.force_stop,
        opts.force_reload,
        opts.toast.unwrap_or(true),
    )?;
    let ms = t0.elapsed().as_millis();
    let kb = (dex_bytes.len() as f64) / 1024.0;
    let dash_part = format_dashboard_telemetry(res.dashboard_refresh_ms, &res.refreshed_dashboards)
        .map(|d| format!(" | {d}"))
        .unwrap_or_default();
    let style = Style::detect_stdout();
    let status_styled = match res.status {
        DeployStatus::Applied => style.bold_green(res.status.as_str()),
        DeployStatus::Unchanged => style.green(res.status.as_str()),
        DeployStatus::Queued => style.bold_yellow(res.status.as_str()),
        DeployStatus::Error | DeployStatus::DeltaBaseMismatch => style.bold_red(res.status.as_str()),
        DeployStatus::Cleared => style.bold(res.status.as_str()),
    };
    println!(
        "FlashFTC {} {status_styled} in {ms}ms {} - {kb:.1} KB, {} OpModes",
        style.cyan(&format!("[{}]", target.display_name())),
        style.dim(&format!("(hub {}ms{dash_part})", res.reload_time_ms)),
        res.op_modes.len(),
    );
    if res.status == DeployStatus::Error {
        return Err(CliError {
            message: res.message,
            details: res.error_details,
        });
    }
    Ok(())
}

fn cmd_watch(
    deploy: &DeployOptions,
    interval_ms: u64,
    debounce_ms: u64,
    no_initial: bool,
) -> Result<(), CliError> {
    let project = discover_ftc_project(deploy.project.as_deref()).map_err(|e| CliError {
        message: e.message,
        details: e.details,
    })?;
    let daemon = DaemonClient::default();
    let req = deploy.to_daemon_request();
    let watch_opts = WatchOptions {
        interval: Duration::from_millis(interval_ms.max(10)),
        debounce: Duration::from_millis(debounce_ms.max(10)),
        no_initial,
        verbose: deploy.common.verbose,
    };
    run_watch_loop(&daemon, &project, &req, &watch_opts).map_err(|e| CliError {
        message: e.message,
        details: e.details,
    })
}

pub fn print_usage() {
    println!(
        "FlashFTC Native CLI (v{CLI_VERSION}) - Sub-200ms FTC Hot-Reload over USB & Wi-Fi ADB

Usage:
  flash [command] [options]

Commands:
  deploy [options]            Build (via warm flashd) & delta-deploy TeamCode (default command)
  watch [options]             Watch TeamCode/src and auto-deploy instantly on save
  doctor [options]            Run pit & setup diagnostics (ADB, udev, hub, runtime, IDE, flashd)
  init-ide [options]          Generate Android Studio .run/FlashFTC*.run.xml configurations
  devices                     List connected USB and Wi-Fi ADB devices (~2ms)
  status [--full]             Query live Control Hub FlashFTC runtime status (~5ms)
  ping                        Fast Control Hub FlashFTC health check (~4ms)
  bench [--iterations N]      Microsecond-precision ADB + ping + status benchmark
  wifi [--bootstrap|--disconnect]
                              Connect Wi-Fi ADB or enable TCP/IP 5555 via USB
  clear [--no-toast]          Clear hot-loaded code & restore base-APK OpModes
  daemon status|start|stop    Inspect or control the warm flashd background daemon

Deploy & Watch Options:
  --project, -p <DIR>         FTC project root or TeamCode directory (auto-detected)
  --full                      Force full merged DEX (bypass delta overlay)
  --force-stop                Force-stop active OpMode instead of queuing reload
  --force                     Force reload even if payload is unchanged
  --no-toast                  Suppress Driver Station toast notification for this deploy/clear
  --compress auto|true|false  Override payload gzip compression
  --interval-ms <N>           Watch poll interval in ms (default: 50)
  --debounce-ms <N>           Watch burst-save debounce window in ms (default: 30)
  --no-initial                Skip initial deploy when starting 'flash watch'

IDE Setup Options (init-ide):
  --project, -p <DIR>         FTC project root or TeamCode directory (auto-detected)
  --overwrite                 Overwrite existing custom run configurations (-Pflash.overwriteIde=true)

Connection Options:
  --mode AUTO|USB|WIFI|SERIAL Transport mode (default: AUTO / project-spec)
  --serial <SERIAL>           Target explicit ADB device serial
  --host <IP>                 Wi-Fi ADB host (default: 192.168.43.1)
  --port <PORT>               Wi-Fi ADB port (default: 5555)
  --server-port <PORT>        FlashFTC on-hub loopback port (default: 18345)
  --no-auto-wifi              Disable automatic Wi-Fi ADB fallback in AUTO mode
  --prefer-wifi               Prefer Wi-Fi ADB over wired USB in AUTO mode
  --adb <PATH>                Explicit path to adb binary (lazy start-server only)
  --verbose, -v               Show detailed on-hub timing breakdown & diagnostics"
    );
}

#[cfg(test)]
mod tests {
    use super::*;

    fn svec(items: &[&str]) -> Vec<String> {
        items.iter().map(|s| (*s).to_owned()).collect()
    }

    #[test]
    fn bare_invocation_defaults_to_deploy() {
        assert_eq!(
            parse_args(&[]).unwrap(),
            CommandAction::Deploy(DeployOptions::default())
        );
    }

    #[test]
    fn parses_deploy_flags_and_preserves_unset_inheritance() {
        let action = parse_args(&svec(&[
            "deploy",
            "--project",
            "/tmp/Shogun-BioBuzz",
            "--full",
            "--mode",
            "USB",
            "--force-stop",
            "--force",
            "--compress=true",
        ]))
        .unwrap();

        match action {
            CommandAction::Deploy(opts) => {
                assert_eq!(opts.project, Some(PathBuf::from("/tmp/Shogun-BioBuzz")));
                assert!(opts.full);
                assert!(opts.force_stop);
                assert!(opts.force_reload);
                assert_eq!(opts.compress, Some(CompressArg::True));
                let ipc = opts.to_daemon_request();
                assert_eq!(ipc.mode, "USB");
                assert_eq!(ipc.wifi_host, ""); // inherits project-spec.json!
                assert_eq!(ipc.wifi_port, 0);
                assert_eq!(ipc.server_port, 0);
                assert_eq!(ipc.compress, "true");
            }
            other => panic!("unexpected action: {other:?}"),
        }
    }

    #[test]
    fn parses_watch_bench_wifi_and_daemon_commands() {
        match parse_args(&svec(&["watch", "--project", ".", "--interval-ms", "25", "--no-initial"])).unwrap() {
            CommandAction::Watch {
                interval_ms,
                no_initial,
                ..
            } => {
                assert_eq!(interval_ms, 25);
                assert!(no_initial);
            }
            other => panic!("unexpected: {other:?}"),
        }

        match parse_args(&svec(&["bench", "--iterations", "20", "--warmup", "3"])).unwrap() {
            CommandAction::Bench {
                iterations, warmup, ..
            } => {
                assert_eq!(iterations, 20);
                assert_eq!(warmup, 3);
            }
            other => panic!("unexpected: {other:?}"),
        }

        match parse_args(&svec(&["wifi", "--bootstrap", "--port", "5555"])).unwrap() {
            CommandAction::Wifi {
                bootstrap,
                disconnect,
                common,
            } => {
                assert!(bootstrap);
                assert!(!disconnect);
                assert_eq!(common.port, Some(5555));
            }
            other => panic!("unexpected: {other:?}"),
        }

        assert_eq!(
            parse_args(&svec(&["daemon", "stop"])).unwrap(),
            CommandAction::Daemon {
                subcommand: DaemonSubcommand::Stop,
                verbose: false
            }
        );
    }

    #[test]
    fn rejects_invalid_flags_cleanly() {
        assert!(parse_args(&svec(&["deploy", "--mode", "BLUETOOTH"])).is_err());
        assert!(parse_args(&svec(&["bench", "--iterations", "0"])).is_err());
        assert!(parse_args(&svec(&["daemon", "restart"])).is_err());
        assert!(parse_args(&svec(&["unknowncmd"])).is_err());
    }

    #[test]
    fn computes_latency_percentiles_accurately() {
        let stats = compute_latency_stats(&[10.0, 2.0, 4.0, 6.0, 8.0]);
        assert!((stats.min_ms - 2.0).abs() < 1e-9);
        assert!((stats.p50_ms - 6.0).abs() < 1e-9);
        assert!((stats.max_ms - 10.0).abs() < 1e-9);
        assert!((stats.avg_ms - 6.0).abs() < 1e-9);

        let empty = compute_latency_stats(&[]);
        assert_eq!(empty.min_ms, 0.0);

        let single = compute_latency_stats(&[3.5]);
        assert!((single.p95_ms - 3.5).abs() < 1e-9);
    }

    #[test]
    fn supports_bare_flags_compress_variants_and_help() {
        match parse_args(&svec(&["--full", "--compress", "auto", "-p", "./app"])).unwrap() {
            CommandAction::Deploy(opts) => {
                assert!(opts.full);
                assert_eq!(opts.compress, Some(CompressArg::Auto));
                assert_eq!(opts.project, Some(PathBuf::from("./app")));
            }
            other => panic!("unexpected: {other:?}"),
        }
        match parse_args(&svec(&["deploy", "--no-compress"])).unwrap() {
            CommandAction::Deploy(opts) => {
                assert_eq!(opts.compress, Some(CompressArg::False));
            }
            other => panic!("unexpected: {other:?}"),
        }
        assert_eq!(parse_args(&svec(&["--help"])).unwrap(), CommandAction::Help);
        assert_eq!(parse_args(&svec(&["deploy", "-h"])).unwrap(), CommandAction::Help);
        assert_eq!(parse_args(&svec(&["-V"])).unwrap(), CommandAction::Version);
    }

    #[test]
    fn parses_doctor_init_ide_and_no_toast_flags() {
        match parse_args(&svec(&[
            "doctor",
            "--project",
            "/tmp/MyFtc",
            "--mode",
            "WIFI",
            "--host",
            "192.168.43.1",
            "--port",
            "5555",
            "-v",
        ]))
        .unwrap()
        {
            CommandAction::Doctor { project, common } => {
                assert_eq!(project, Some(PathBuf::from("/tmp/MyFtc")));
                assert_eq!(common.mode, Some(ConnectionMode::Wifi));
                assert_eq!(common.host.as_deref(), Some("192.168.43.1"));
                assert_eq!(common.port, Some(5555));
                assert!(common.verbose);
            }
            other => panic!("unexpected: {other:?}"),
        }

        match parse_args(&svec(&["init-ide", "-p", "/tmp/MyFtc", "--overwrite", "-v"])).unwrap() {
            CommandAction::InitIde {
                project,
                overwrite,
                verbose,
            } => {
                assert_eq!(project, Some(PathBuf::from("/tmp/MyFtc")));
                assert!(overwrite);
                assert!(verbose);
            }
            other => panic!("unexpected: {other:?}"),
        }

        match parse_args(&svec(&["deploy", "--no-toast"])).unwrap() {
            CommandAction::Deploy(opts) => {
                assert_eq!(opts.toast, Some(false));
                assert_eq!(opts.to_daemon_request().toast, Some(false));
            }
            other => panic!("unexpected: {other:?}"),
        }

        match parse_args(&svec(&["clear", "--no-toast", "--mode", "USB"])).unwrap() {
            CommandAction::Clear { common, no_toast } => {
                assert!(no_toast);
                assert_eq!(common.mode, Some(ConnectionMode::Usb));
            }
            other => panic!("unexpected: {other:?}"),
        }
    }

    #[test]
    fn formats_runtime_status_with_and_without_active_warning() {
        assert_eq!(CLI_VERSION, "0.5.0");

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
            uptime_ms: 90_000,
            base_apk_update_time_ms: 0,
            base_apk_fingerprint: Some("6d558233eb12abcd".into()),
            loaded_op_modes: vec![],
            last_error: None,
            active_warning: Some(
                "FlashFTC hot-load error: Unsupported Content-Encoding: br".into(),
            ),
            delta_depth: 0,
            detected_dashboards: vec!["Panels".into(), "Pedro".into()],
        };

        let plain = format_runtime_status(&status, Style::plain());
        assert!(!plain.contains('\x1b'));
        assert!(plain.contains(
            "Warning:      FlashFTC hot-load error: Unsupported Content-Encoding: br (run 'flash' or 'flash clear' to clear)\n"
        ));

        let colored = format_runtime_status(&status, Style::ansi());
        assert!(colored.contains("\x1b[1;33mFlashFTC hot-load error: Unsupported Content-Encoding: br\x1b[0m"));

        status.active_warning = None;
        let clean = format_runtime_status(&status, Style::plain());
        assert!(!clean.contains("Warning:"));

        status.active_warning = Some("   ".into());
        let blank = format_runtime_status(&status, Style::plain());
        assert!(!blank.contains("Warning:"));
    }
}
