//! Native Unix domain socket IPC client for the warm `flashd` compiler/deploy daemon.
//!
//! Uses `std::os::unix::net::UnixStream` (zero crates, <0.5 ms connect) with optional
//! loopback TCP fallback (from `flashd.json`) and automatic detached `flashd` spawning
//! plus one-time Gradle `flashExportSpec` bootstrapping.

use std::env;
use std::fmt;
use std::fs::{self, OpenOptions};
use std::io::{BufRead, BufReader, Read, Write};
use std::net::{SocketAddr, TcpStream};
use std::path::{Path, PathBuf};
use std::process::{Command, Stdio};
use std::thread;
use std::time::{Duration, Instant};

#[cfg(unix)]
use std::os::unix::net::UnixStream;
#[cfg(unix)]
use std::os::unix::process::CommandExt;

use crate::adb::home_dir;
use crate::json::{parse_json, JsonValue};
use crate::protocol::DeployResult;
use crate::term::Style;

const MAX_IPC_LINE_BYTES: usize = 16 * 1024 * 1024;
const DEFAULT_CONTROL_TIMEOUT: Duration = Duration::from_secs(5);
const DEFAULT_DEPLOY_TIMEOUT: Duration = Duration::from_secs(180);
const DEFAULT_STARTUP_TIMEOUT: Duration = Duration::from_secs(20);

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct DaemonError {
    pub message: String,
    pub details: Option<String>,
}

impl DaemonError {
    pub fn new(message: impl Into<String>) -> Self {
        Self {
            message: message.into(),
            details: None,
        }
    }

    pub fn with_details(message: impl Into<String>, details: Option<String>) -> Self {
        Self {
            message: message.into(),
            details,
        }
    }
}

impl fmt::Display for DaemonError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(&self.message)
    }
}

impl std::error::Error for DaemonError {}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct DaemonPingResponse {
    pub ok: bool,
    pub pid: i64,
    pub version: String,
    pub uptime_ms: i64,
    pub active_projects: i64,
    pub idle_timeout_ms: i64,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct DaemonSessionSummary {
    pub project_dir: String,
    pub active_generation_id: Option<String>,
    pub delta_depth: i64,
    pub raw_json: String,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct DaemonStatusResponse {
    pub ok: bool,
    pub pid: i64,
    pub version: String,
    pub socket_path: String,
    pub uptime_ms: i64,
    pub idle_ms: i64,
    pub idle_timeout_ms: i64,
    pub sessions_count: usize,
    pub sessions: Vec<DaemonSessionSummary>,
}

#[derive(Debug, Clone, Default)]
pub struct DaemonDeployRequest {
    pub project_dir: String,
    pub spec_path: String,
    pub mode: String,
    pub serial: String,
    pub wifi_host: String,
    pub wifi_port: u16,
    pub server_port: u16,
    pub force_full: bool,
    pub force_stop: bool,
    pub force_reload: bool,
    pub compress: String,
    pub toast: Option<bool>,
}

impl DaemonDeployRequest {
    pub fn to_json(&self) -> String {
        JsonValue::object(vec![
            ("cmd", JsonValue::from("deploy")),
            ("projectDir", JsonValue::from(self.project_dir.clone())),
            ("specPath", JsonValue::from(self.spec_path.clone())),
            ("mode", JsonValue::from(self.mode.clone())),
            ("serial", JsonValue::from(self.serial.clone())),
            ("wifiHost", JsonValue::from(self.wifi_host.clone())),
            ("wifiPort", JsonValue::from(self.wifi_port)),
            ("serverPort", JsonValue::from(self.server_port)),
            ("forceFull", JsonValue::from(self.force_full)),
            ("forceStop", JsonValue::from(self.force_stop)),
            ("forceReload", JsonValue::from(self.force_reload)),
            ("compress", JsonValue::from(self.compress.clone())),
            ("toast", JsonValue::from(self.toast)),
        ])
        .to_json_string()
    }
}

#[derive(Debug, Clone)]
pub struct DaemonDeployResponse {
    pub ok: bool,
    pub status: String,
    pub message: String,
    pub device: String,
    pub serial: String,
    pub transport: String,
    pub is_delta: bool,
    pub delta_depth: i64,
    pub delta_fallback: bool,
    pub compile_strategy: String,
    pub compiled_files: Vec<String>,
    pub changed_classes: i64,
    pub total_classes: i64,
    pub dex_bytes: u64,
    pub wire_mode: String,
    pub generation_id: String,
    pub sha256: String,
    pub op_mode_count: i64,
    pub tele_op_count: i64,
    pub auto_count: i64,
    pub scan_src_ms: i64,
    pub compile_ms: i64,
    pub abi_check_ms: i64,
    pub dex_ms: i64,
    pub transfer_ms: i64,
    pub hub_reload_ms: i64,
    pub dashboard_refresh_ms: i64,
    pub refreshed_dashboards: Vec<String>,
    pub warnings: Vec<String>,
    pub total_ms: i64,
    pub error: Option<String>,
    pub error_code: Option<String>,
    pub error_details: Option<String>,
    pub deploy_result: Option<DeployResult>,
}

impl DaemonDeployResponse {
    pub fn from_json_value(v: &JsonValue) -> Result<Self, DaemonError> {
        if v.as_object().is_none() {
            return Err(DaemonError::new("Invalid flashd deploy response: expected JSON object"));
        }
        let deploy_result = v
            .get("deployResult")
            .and_then(|dr| DeployResult::from_json_value(dr).ok());
        let top_dash_ms = v.get_i64("dashboardRefreshMs").unwrap_or(0);
        let top_dash_list = v.get_string_vec("refreshedDashboards");
        let dashboard_refresh_ms = if top_dash_ms > 0 {
            top_dash_ms
        } else {
            deploy_result
                .as_ref()
                .map(|dr| dr.dashboard_refresh_ms)
                .unwrap_or(0)
        };
        let refreshed_dashboards = if !top_dash_list.is_empty() {
            top_dash_list
        } else {
            deploy_result
                .as_ref()
                .map(|dr| dr.refreshed_dashboards.clone())
                .unwrap_or_default()
        };
        Ok(Self {
            ok: v.get_bool("ok").unwrap_or(false),
            status: v.get_str("status").unwrap_or("ERROR").to_owned(),
            message: v.get_str("message").unwrap_or("").to_owned(),
            device: v.get_str("device").unwrap_or("").to_owned(),
            serial: v.get_str("serial").unwrap_or("").to_owned(),
            transport: v.get_str("transport").unwrap_or("").to_owned(),
            is_delta: v.get_bool("isDelta").unwrap_or(false),
            delta_depth: v.get_i64("deltaDepth").unwrap_or(0),
            delta_fallback: v.get_bool("deltaFallback").unwrap_or(false),
            compile_strategy: v.get_str("compileStrategy").unwrap_or("").to_owned(),
            compiled_files: v.get_string_vec("compiledFiles"),
            changed_classes: v.get_i64("changedClasses").unwrap_or(0),
            total_classes: v.get_i64("totalClasses").unwrap_or(0),
            dex_bytes: v.get_u64("dexBytes").unwrap_or(0),
            wire_mode: v.get_str("wireMode").unwrap_or("raw").to_owned(),
            generation_id: v.get_str("generationId").unwrap_or("").to_owned(),
            sha256: v.get_str("sha256").unwrap_or("").to_owned(),
            op_mode_count: v.get_i64("opModeCount").unwrap_or(0),
            tele_op_count: v.get_i64("teleOpCount").unwrap_or(0),
            auto_count: v.get_i64("autoCount").unwrap_or(0),
            scan_src_ms: v.get_i64("scanSrcMs").unwrap_or(0),
            compile_ms: v.get_i64("compileMs").unwrap_or(0),
            abi_check_ms: v.get_i64("abiCheckMs").unwrap_or(0),
            dex_ms: v.get_i64("dexMs").unwrap_or(0),
            transfer_ms: v.get_i64("transferMs").unwrap_or(0),
            hub_reload_ms: v.get_i64("hubReloadMs").unwrap_or(0),
            dashboard_refresh_ms,
            refreshed_dashboards,
            warnings: v.get_string_vec("warnings"),
            total_ms: v.get_i64("totalMs").unwrap_or(0),
            error: v.get_str("error").map(ToOwned::to_owned),
            error_code: v.get_str("errorCode").map(ToOwned::to_owned),
            error_details: v.get_str("errorDetails").map(ToOwned::to_owned),
            deploy_result,
        })
    }
}

#[derive(Debug, Clone)]
pub struct FtcProject {
    pub root_dir: PathBuf,
    pub module_dir: PathBuf,
    pub module_path: String,
    pub spec_path: PathBuf,
}

pub fn flashftc_home() -> PathBuf {
    if let Ok(custom) = env::var("FLASHFTC_HOME") {
        let trimmed = custom.trim();
        if !trimmed.is_empty() {
            return PathBuf::from(trimmed);
        }
    }
    home_dir()
        .map(|h| h.join(".flashftc"))
        .unwrap_or_else(|| PathBuf::from(".flashftc"))
}

pub fn default_socket_path() -> PathBuf {
    if let Ok(custom) = env::var("FLASHFTC_SOCKET") {
        let trimmed = custom.trim();
        if !trimmed.is_empty() {
            return PathBuf::from(trimmed);
        }
    }
    flashftc_home().join("flashd.sock")
}

pub fn default_state_file_path() -> PathBuf {
    flashftc_home().join("flashd.json")
}

pub fn default_log_file_path() -> PathBuf {
    flashftc_home().join("flashd.log")
}

#[derive(Debug, Clone)]
pub struct DaemonClient {
    pub home_dir: PathBuf,
    pub socket_path: PathBuf,
    pub state_file: PathBuf,
    pub log_file: PathBuf,
    pub explicit_daemon_bin: Option<PathBuf>,
    pub startup_timeout: Duration,
}

impl Default for DaemonClient {
    fn default() -> Self {
        let home = flashftc_home();
        let socket_path = default_socket_path();
        Self {
            state_file: home.join("flashd.json"),
            log_file: home.join("flashd.log"),
            home_dir: home,
            socket_path,
            explicit_daemon_bin: None,
            startup_timeout: DEFAULT_STARTUP_TIMEOUT,
        }
    }
}

impl DaemonClient {
    pub fn with_socket_path(socket_path: PathBuf) -> Self {
        let home = socket_path
            .parent()
            .map(Path::to_path_buf)
            .unwrap_or_else(flashftc_home);
        Self {
            state_file: home.join("flashd.json"),
            log_file: home.join("flashd.log"),
            home_dir: home,
            socket_path,
            explicit_daemon_bin: None,
            startup_timeout: DEFAULT_STARTUP_TIMEOUT,
        }
    }

    pub fn ping(&self) -> Result<DaemonPingResponse, DaemonError> {
        let req = JsonValue::object(vec![("cmd", JsonValue::from("ping"))]).to_json_string();
        let val = self.send_ndjson(&req, DEFAULT_CONTROL_TIMEOUT)?;
        let ok = val.get_bool("ok").unwrap_or(false);
        if !ok {
            return Err(DaemonError::new(
                val.get_str("error")
                    .unwrap_or("flashd ping returned ok=false"),
            ));
        }
        Ok(DaemonPingResponse {
            ok,
            pid: val.get_i64("pid").unwrap_or(0),
            version: val.get_str("version").unwrap_or("unknown").to_owned(),
            uptime_ms: val.get_i64("uptimeMs").unwrap_or(0),
            active_projects: val.get_i64("activeProjects").unwrap_or(0),
            idle_timeout_ms: val.get_i64("idleTimeoutMs").unwrap_or(0),
        })
    }

    pub fn status(&self, project_dir: &str) -> Result<DaemonStatusResponse, DaemonError> {
        let req = JsonValue::object(vec![
            ("cmd", JsonValue::from("status")),
            ("projectDir", JsonValue::from(project_dir)),
        ])
        .to_json_string();
        let val = self.send_ndjson(&req, DEFAULT_CONTROL_TIMEOUT)?;
        let ok = val.get_bool("ok").unwrap_or(false);
        if !ok {
            return Err(DaemonError::new(
                val.get_str("error")
                    .unwrap_or("flashd status returned ok=false"),
            ));
        }
        let mut sessions = Vec::new();
        if let Some(arr) = val.get_array("sessions") {
            for item in arr {
                sessions.push(DaemonSessionSummary {
                    project_dir: item
                        .get_str("projectDir")
                        .unwrap_or("(unknown)")
                        .to_owned(),
                    active_generation_id: item
                        .get_str("activeGenerationId")
                        .or_else(|| item.get_str("generationId"))
                        .map(ToOwned::to_owned),
                    delta_depth: item.get_i64("deltaDepth").unwrap_or(0),
                    raw_json: item.to_json_string(),
                });
            }
        }
        Ok(DaemonStatusResponse {
            ok,
            pid: val.get_i64("pid").unwrap_or(0),
            version: val.get_str("version").unwrap_or("unknown").to_owned(),
            socket_path: val
                .get_str("socketPath")
                .map(ToOwned::to_owned)
                .unwrap_or_else(|| self.socket_path.display().to_string()),
            uptime_ms: val.get_i64("uptimeMs").unwrap_or(0),
            idle_ms: val.get_i64("idleMs").unwrap_or(0),
            idle_timeout_ms: val.get_i64("idleTimeoutMs").unwrap_or(0),
            sessions_count: sessions.len(),
            sessions,
        })
    }

    pub fn stop(&self) -> Result<String, DaemonError> {
        let req = JsonValue::object(vec![("cmd", JsonValue::from("stop"))]).to_json_string();
        let val = self.send_ndjson(&req, DEFAULT_CONTROL_TIMEOUT)?;
        let msg = val
            .get_str("message")
            .unwrap_or("Shutting down flashd")
            .to_owned();
        // Wait briefly for daemon socket shutdown so consecutive `daemon status` calls don't race.
        let deadline = Instant::now() + Duration::from_secs(1);
        while Instant::now() < deadline {
            if self.ping().is_err() {
                break;
            }
            thread::sleep(Duration::from_millis(20));
        }
        Ok(msg)
    }

    pub fn invalidate(&self, project_dir: &str) -> Result<(), DaemonError> {
        let req = JsonValue::object(vec![
            ("cmd", JsonValue::from("invalidate")),
            ("projectDir", JsonValue::from(project_dir)),
        ])
        .to_json_string();
        let val = self.send_ndjson(&req, DEFAULT_CONTROL_TIMEOUT)?;
        if !val.get_bool("ok").unwrap_or(false) {
            return Err(DaemonError::new(
                val.get_str("error")
                    .unwrap_or("flashd invalidate returned ok=false"),
            ));
        }
        Ok(())
    }

    pub fn deploy(&self, req: &DaemonDeployRequest) -> Result<DaemonDeployResponse, DaemonError> {
        let payload = req.to_json();
        let val = self.send_ndjson(&payload, DEFAULT_DEPLOY_TIMEOUT)?;
        DaemonDeployResponse::from_json_value(&val)
    }

    /// Ensures `flashd` is running, auto-spawning it detached and polling `ping` if needed.
    pub fn ensure_running(&self) -> Result<DaemonPingResponse, DaemonError> {
        if let Ok(pong) = self.ping() {
            return Ok(pong);
        }

        let bin = self
            .explicit_daemon_bin
            .clone()
            .filter(|p| p.is_file())
            .or_else(find_daemon_binary)
            .ok_or_else(|| {
                DaemonError::new(
                    "flashd daemon is not running and executable could not be found. \
                     Build it with './gradlew :flashftc-daemon:installDist' or set FLASHFTC_DAEMON.",
                )
            })?;

        let _ = fs::create_dir_all(&self.home_dir);
        if let Some(parent) = self.socket_path.parent() {
            let _ = fs::create_dir_all(parent);
        }

        let log_stdout = OpenOptions::new()
            .create(true)
            .append(true)
            .open(&self.log_file);
        let (stdout_cfg, stderr_cfg) = match log_stdout {
            Ok(f) => match f.try_clone() {
                Ok(f2) => (Stdio::from(f), Stdio::from(f2)),
                Err(_) => (Stdio::from(f), Stdio::null()),
            },
            Err(_) => (Stdio::null(), Stdio::null()),
        };

        let mut cmd = Command::new(&bin);
        cmd.stdin(Stdio::null())
            .stdout(stdout_cfg)
            .stderr(stderr_cfg)
            .env("FLASHFTC_HOME", &self.home_dir)
            .env("FLASHFTC_SOCKET", &self.socket_path);

        // Detach into its own process group so SIGINT (Ctrl+C in `flash watch`)
        // does not terminate the warm background daemon.
        #[cfg(unix)]
        {
            cmd.process_group(0);
        }

        let mut child = cmd.spawn().map_err(|e| {
            DaemonError::new(format!(
                "Failed to launch flashd at '{}': {e}",
                bin.display()
            ))
        })?;

        let deadline = Instant::now() + self.startup_timeout;
        let mut attempt: u32 = 0;
        loop {
            if let Ok(pong) = self.ping() {
                return Ok(pong);
            }
            match child.try_wait() {
                Ok(Some(exit_status)) => {
                    // Another flashd instance might have raced and won the bind; re-check ping once.
                    if let Ok(pong) = self.ping() {
                        return Ok(pong);
                    }
                    let tail = read_log_tail(&self.log_file, 20);
                    return Err(DaemonError::with_details(
                        format!(
                            "flashd exited immediately on startup ({exit_status}). Log: {}",
                            self.log_file.display()
                        ),
                        tail,
                    ));
                }
                Ok(None) => {}
                Err(_) => {}
            }
            if Instant::now() >= deadline {
                let tail = read_log_tail(&self.log_file, 20);
                return Err(DaemonError::with_details(
                    format!(
                        "Timed out after {}s waiting for flashd at '{}'. Check {}",
                        self.startup_timeout.as_secs(),
                        self.socket_path.display(),
                        self.log_file.display()
                    ),
                    tail,
                ));
            }
            attempt = attempt.saturating_add(1);
            let sleep_ms = if attempt < 25 { 20 } else { 50 };
            thread::sleep(Duration::from_millis(sleep_ms));
        }
    }

    fn send_ndjson(&self, single_line_json: &str, timeout: Duration) -> Result<JsonValue, DaemonError> {
        #[cfg(unix)]
        {
            match self.send_unix_ndjson(single_line_json, timeout) {
                Ok(val) => Ok(val),
                Err(unix_err) => {
                    if let Some(port) = read_state_tcp_port(&self.state_file) {
                        if let Ok(val) = self.send_tcp_ndjson(port, single_line_json, timeout) {
                            return Ok(val);
                        }
                    }
                    Err(unix_err)
                }
            }
        }

        #[cfg(not(unix))]
        {
            if let Some(port) = read_state_tcp_port(&self.state_file) {
                return self.send_tcp_ndjson(port, single_line_json, timeout);
            }
            Err(DaemonError::new(
                "Unix domain sockets are unavailable on this OS and no flashd TCP port was found in flashd.json.",
            ))
        }
    }

    #[cfg(unix)]
    fn send_unix_ndjson(
        &self,
        single_line_json: &str,
        timeout: Duration,
    ) -> Result<JsonValue, DaemonError> {
        let mut stream = UnixStream::connect(&self.socket_path).map_err(|e| {
            DaemonError::new(format!(
                "Could not connect to flashd socket '{}': {e}",
                self.socket_path.display()
            ))
        })?;
        let _ = stream.set_read_timeout(Some(timeout));
        let _ = stream.set_write_timeout(Some(timeout));

        let mut payload = Vec::with_capacity(single_line_json.len() + 1);
        payload.extend_from_slice(single_line_json.as_bytes());
        payload.push(b'\n');
        stream.write_all(&payload).map_err(|e| {
            DaemonError::new(format!("Failed writing request to flashd socket: {e}"))
        })?;
        stream.flush().map_err(|e| {
            DaemonError::new(format!("Failed flushing request to flashd socket: {e}"))
        })?;

        let mut reader = BufReader::with_capacity(16 * 1024, stream);
        let line = read_ndjson_line(&mut reader)?;
        parse_json(&line).map_err(|e| {
            DaemonError::with_details(
                format!("Invalid JSON response from flashd: {e}"),
                Some(line),
            )
        })
    }

    fn send_tcp_ndjson(
        &self,
        tcp_port: u16,
        single_line_json: &str,
        timeout: Duration,
    ) -> Result<JsonValue, DaemonError> {
        let addr: SocketAddr = ([127, 0, 0, 1], tcp_port).into();
        let mut stream = TcpStream::connect_timeout(&addr, Duration::from_secs(2)).map_err(|e| {
            DaemonError::new(format!(
                "Could not connect to flashd TCP 127.0.0.1:{tcp_port}: {e}"
            ))
        })?;
        let _ = stream.set_nodelay(true);
        let _ = stream.set_read_timeout(Some(timeout));
        let _ = stream.set_write_timeout(Some(timeout));

        let mut payload = Vec::with_capacity(single_line_json.len() + 1);
        payload.extend_from_slice(single_line_json.as_bytes());
        payload.push(b'\n');
        stream
            .write_all(&payload)
            .and_then(|_| stream.flush())
            .map_err(|e| DaemonError::new(format!("Failed writing request to flashd TCP: {e}")))?;

        let mut reader = BufReader::with_capacity(16 * 1024, stream);
        let line = read_ndjson_line(&mut reader)?;
        parse_json(&line).map_err(|e| {
            DaemonError::with_details(
                format!("Invalid JSON response from flashd: {e}"),
                Some(line),
            )
        })
    }
}

fn read_ndjson_line<R: BufRead>(reader: &mut R) -> Result<String, DaemonError> {
    let mut buf = Vec::with_capacity(512);
    loop {
        let available = reader
            .fill_buf()
            .map_err(|e| DaemonError::new(format!("Failed reading response from flashd: {e}")))?;
        if available.is_empty() {
            break;
        }
        if let Some(pos) = available.iter().position(|&b| b == b'\n') {
            if buf.len() + pos > MAX_IPC_LINE_BYTES {
                return Err(DaemonError::new("flashd response exceeded 16 MiB limit"));
            }
            buf.extend_from_slice(&available[..pos]);
            reader.consume(pos + 1);
            break;
        }
        let n = available.len();
        if buf.len() + n > MAX_IPC_LINE_BYTES {
            return Err(DaemonError::new("flashd response exceeded 16 MiB limit"));
        }
        buf.extend_from_slice(available);
        reader.consume(n);
    }
    while matches!(buf.last(), Some(b'\r' | b'\n')) {
        buf.pop();
    }
    if buf.is_empty() {
        return Err(DaemonError::new(
            "flashd closed the connection without sending a response",
        ));
    }
    String::from_utf8(buf)
        .map_err(|e| DaemonError::new(format!("flashd returned non-UTF-8 response: {e}")))
}

fn read_state_tcp_port(state_file: &Path) -> Option<u16> {
    let text = fs::read_to_string(state_file).ok()?;
    let val = parse_json(&text).ok()?;
    let port = val.get_i64("tcpPort")?;
    if port > 0 && port <= i64::from(u16::MAX) {
        Some(port as u16)
    } else {
        None
    }
}

fn read_log_tail(path: &Path, max_lines: usize) -> Option<String> {
    let mut file = fs::File::open(path).ok()?;
    let mut buf = String::new();
    let _ = file.read_to_string(&mut buf);
    let lines: Vec<&str> = buf.lines().collect();
    if lines.is_empty() {
        return None;
    }
    let start = lines.len().saturating_sub(max_lines);
    Some(lines[start..].join("\n"))
}

/// Locates the `flashd` launch script according to priority:
/// 1. `FLASHFTC_DAEMON` env var
/// 2. Sibling/ancestor repo `flashftc-daemon/build/install/flashd/bin/flashd`
///    or `flashftc-daemon/build/install/flashftc-daemon/bin/flashftc-daemon`
///    (relative to current executable, then relative to CWD)
/// 3. `flashd` or `flashftc-daemon` on `PATH`
pub fn find_daemon_binary() -> Option<PathBuf> {
    if let Ok(explicit) = env::var("FLASHFTC_DAEMON") {
        let trimmed = explicit.trim();
        if !trimmed.is_empty() {
            let p = PathBuf::from(trimmed);
            if p.is_file() {
                return Some(p);
            }
        }
    }

    let script_names: &[&str] = if cfg!(windows) {
        &["flashd.bat", "flashftc-daemon.bat"]
    } else {
        &["flashd", "flashftc-daemon"]
    };

    let mut candidates = Vec::new();

    if let Ok(exe) = env::current_exe() {
        if let Some(exe_dir) = exe.parent() {
            for name in script_names {
                candidates.push(exe_dir.join(name));
            }
            for ancestor in exe_dir.ancestors().take(5) {
                push_repo_daemon_candidates(ancestor, script_names, &mut candidates);
            }
        }
    }

    if let Ok(cwd) = env::current_dir() {
        for ancestor in cwd.ancestors().take(5) {
            push_repo_daemon_candidates(ancestor, script_names, &mut candidates);
        }
    }

    if let Ok(path_env) = env::var("PATH") {
        for dir in env::split_paths(&path_env) {
            if !dir.as_os_str().is_empty() {
                for name in script_names {
                    candidates.push(dir.join(name));
                }
            }
        }
    }

    candidates.into_iter().find(|p| p.is_file())
}

fn push_repo_daemon_candidates(base: &Path, script_names: &[&str], out: &mut Vec<PathBuf>) {
    out.push(
        base.join("flashftc-daemon")
            .join("build")
            .join("install")
            .join("flashd")
            .join("bin")
            .join(script_names[0]),
    );
    out.push(
        base.join("flashftc-daemon")
            .join("build")
            .join("install")
            .join("flashftc-daemon")
            .join("bin")
            .join(script_names[1]),
    );
}

/// Auto-detects an FTC Robot Controller project containing `TeamCode/` starting from
/// `explicit_dir` (or current working directory) and walking up ancestor directories.
pub fn discover_ftc_project(explicit_dir: Option<&Path>) -> Result<FtcProject, DaemonError> {
    let start = match explicit_dir {
        Some(p) => {
            if !p.exists() {
                return Err(DaemonError::new(format!(
                    "Project directory does not exist: {}",
                    p.display()
                )));
            }
            clean_abs_path(p)
        }
        None => {
            let cwd = env::current_dir()
                .map_err(|e| DaemonError::new(format!("Could not read current directory: {e}")))?;
            clean_abs_path(&cwd)
        }
    };

    for dir in start.ancestors() {
        // Case 1: directory contains `TeamCode/`
        let candidate_tc = dir.join("TeamCode");
        if candidate_tc.is_dir() {
            let spec_path = resolve_spec_path(dir, &candidate_tc);
            return Ok(FtcProject {
                root_dir: dir.to_path_buf(),
                module_dir: candidate_tc,
                module_path: ":TeamCode".to_owned(),
                spec_path,
            });
        }
        // Case 2: we are inside `TeamCode` itself
        if dir.file_name().and_then(|n| n.to_str()) == Some("TeamCode") {
            if let Some(parent) = dir.parent() {
                let spec_path = resolve_spec_path(parent, dir);
                return Ok(FtcProject {
                    root_dir: parent.to_path_buf(),
                    module_dir: dir.to_path_buf(),
                    module_path: ":TeamCode".to_owned(),
                    spec_path,
                });
            }
        }
    }

    // Fallback: if the explicit directory directly contains a pre-exported project-spec.json
    let direct_spec = start
        .join("build")
        .join("intermediates")
        .join("flashftc")
        .join("project-spec.json");
    if direct_spec.is_file() {
        let module_name = start
            .file_name()
            .and_then(|n| n.to_str())
            .map(|n| format!(":{n}"))
            .unwrap_or_else(|| ":TeamCode".to_owned());
        let root_dir = start
            .parent()
            .filter(|p| p.join("gradlew").is_file() || p.join("gradlew.bat").is_file())
            .map(Path::to_path_buf)
            .unwrap_or_else(|| start.clone());
        return Ok(FtcProject {
            root_dir,
            module_dir: start,
            module_path: module_name,
            spec_path: direct_spec,
        });
    }

    Err(DaemonError::new(format!(
        "Could not find an FTC project (no TeamCode/ directory in '{}' or its parent directories). \
         Pass --project <path-to-ftc-repo>.",
        start.display()
    )))
}

fn clean_abs_path(path: &Path) -> PathBuf {
    let canonical = fs::canonicalize(path).unwrap_or_else(|_| path.to_path_buf());
    #[cfg(windows)]
    {
        if let Some(s) = canonical.to_str() {
            if let Some(stripped) = s.strip_prefix(r"\\?\") {
                return PathBuf::from(stripped);
            }
        }
    }
    canonical
}

fn resolve_spec_path(root_dir: &Path, module_dir: &Path) -> PathBuf {
    let module_spec = module_dir
        .join("build")
        .join("intermediates")
        .join("flashftc")
        .join("project-spec.json");
    if module_spec.is_file() {
        return module_spec;
    }
    let root_spec = root_dir
        .join("build")
        .join("intermediates")
        .join("flashftc")
        .join("project-spec.json");
    if root_spec.is_file() {
        return root_spec;
    }
    module_spec
}

/// Ensures `project-spec.json` exists for `project`. If missing, automatically runs
/// `./gradlew :TeamCode:flashExportSpec --configuration-cache` once to bootstrap it.
pub fn ensure_project_spec(project: &FtcProject, verbose: bool) -> Result<PathBuf, DaemonError> {
    if project.spec_path.is_file() {
        return Ok(project.spec_path.clone());
    }
    let alt_root_spec = project
        .root_dir
        .join("build")
        .join("intermediates")
        .join("flashftc")
        .join("project-spec.json");
    if alt_root_spec.is_file() {
        return Ok(alt_root_spec);
    }

    let gradlew = if cfg!(windows) {
        project.root_dir.join("gradlew.bat")
    } else {
        project.root_dir.join("gradlew")
    };
    if !gradlew.is_file() {
        return Err(DaemonError::new(format!(
            "project-spec.json is missing at '{}' and Gradle wrapper '{}' was not found.",
            project.spec_path.display(),
            gradlew.display()
        )));
    }

    let task = format!("{}:flashExportSpec", project.module_path);
    eprintln!(
        "Bootstrapping FlashFTC project spec ({task}) - one-time Gradle export..."
    );

    let mut cmd = Command::new(&gradlew);
    cmd.current_dir(&project.root_dir)
        .arg(&task)
        .arg("--configuration-cache")
        .stdin(Stdio::null());

    if verbose {
        cmd.stdout(Stdio::inherit()).stderr(Stdio::inherit());
        let status = cmd.status().map_err(|e| {
            DaemonError::new(format!(
                "Failed executing '{}': {e}",
                gradlew.display()
            ))
        })?;
        if !status.success() {
            return Err(DaemonError::new(format!(
                "Gradle spec bootstrap '{task}' failed ({status})."
            )));
        }
    } else {
        let output = cmd.output().map_err(|e| {
            DaemonError::new(format!(
                "Failed executing '{}': {e}",
                gradlew.display()
            ))
        })?;
        if !output.status.success() {
            let combined = format!(
                "{}\n{}",
                String::from_utf8_lossy(&output.stdout),
                String::from_utf8_lossy(&output.stderr)
            );
            return Err(DaemonError::with_details(
                format!("Gradle spec bootstrap '{task}' failed ({}).", output.status),
                Some(combined.trim().to_owned()),
            ));
        }
    }

    let resolved = resolve_spec_path(&project.root_dir, &project.module_dir);
    if !resolved.is_file() {
        return Err(DaemonError::new(format!(
            "Gradle task '{task}' succeeded, but '{}' was not created.",
            resolved.display()
        )));
    }
    Ok(resolved)
}

/// Formats dashboard refresh telemetry when any dashboard refreshed, e.g.:
/// `dash 4ms [Panels(3), Pedro(4), FtcDashboard(2)]`
pub fn format_dashboard_telemetry(
    dashboard_refresh_ms: i64,
    refreshed_dashboards: &[String],
) -> Option<String> {
    if refreshed_dashboards.is_empty() && dashboard_refresh_ms <= 0 {
        return None;
    }
    if refreshed_dashboards.is_empty() {
        Some(format!("dash {dashboard_refresh_ms}ms"))
    } else {
        Some(format!(
            "dash {dashboard_refresh_ms}ms [{}]",
            refreshed_dashboards.join(", ")
        ))
    }
}

/// Formats the crisp single-line FlashFTC deploy summary (plain ASCII, zero ANSI escapes):
/// `FlashFTC [USB: de55d91bca8a7af5] DELTA APPLIED in 148ms (src 2ms | kotlinc 68ms | d8 12ms | adb 8ms | hub 21ms) - 6.4 KB, 12 OpModes`
pub fn format_deploy_summary(resp: &DaemonDeployResponse, wall_ms: u64) -> String {
    format_deploy_summary_styled(resp, wall_ms, Style::plain())
}

/// Formats the single-line FlashFTC deploy summary with subtle ANSI styling when `style.enabled`.
pub fn format_deploy_summary_styled(
    resp: &DaemonDeployResponse,
    wall_ms: u64,
    style: Style,
) -> String {
    let device_tag = if !resp.transport.is_empty() && !resp.serial.is_empty() {
        format!("{}: {}", resp.transport, resp.serial)
    } else if !resp.device.is_empty() {
        resp.device.clone()
    } else if !resp.serial.is_empty() {
        resp.serial.clone()
    } else {
        "Hub".to_owned()
    };

    let status_upper = resp.status.to_ascii_uppercase();
    let mode_and_status = if status_upper == "UNCHANGED" {
        "UNCHANGED".to_owned()
    } else if resp.is_delta {
        format!("DELTA {status_upper}")
    } else if resp.delta_fallback {
        format!("FULL {status_upper} (fallback)")
    } else {
        format!("FULL {status_upper}")
    };

    let styled_status = match status_upper.as_str() {
        "APPLIED" => style.bold_green(&mode_and_status),
        "UNCHANGED" => style.green(&mode_and_status),
        "QUEUED" => style.bold_yellow(&mode_and_status),
        "ERROR" | "DELTA_BASE_MISMATCH" => style.bold_red(&mode_and_status),
        _ => style.bold(&mode_and_status),
    };

    let shown_total_ms = if resp.total_ms > 0 {
        resp.total_ms as u64
    } else {
        wall_ms
    };

    let compiler_label = match resp.compile_strategy.to_ascii_lowercase().as_str() {
        s if s.contains("java") && s.contains("kt") => "kotlinc+javac",
        s if s.contains("java") => "javac",
        "none" | "cached" | "unchanged" => "compile",
        _ => "kotlinc",
    };

    let mut stages = vec![
        format!("src {}ms", resp.scan_src_ms),
        format!("{compiler_label} {}ms", resp.compile_ms),
    ];
    if resp.abi_check_ms > 0 {
        stages.push(format!("abi {}ms", resp.abi_check_ms));
    }
    stages.push(format!("d8 {}ms", resp.dex_ms));
    stages.push(format!("adb {}ms", resp.transfer_ms));
    stages.push(format!("hub {}ms", resp.hub_reload_ms));
    if let Some(dash) = format_dashboard_telemetry(resp.dashboard_refresh_ms, &resp.refreshed_dashboards) {
        stages.push(dash);
    }

    let kb = (resp.dex_bytes as f64) / 1024.0;
    let op_word = if resp.op_mode_count == 1 {
        "OpMode"
    } else {
        "OpModes"
    };
    let wire_tag = if resp.wire_mode.eq_ignore_ascii_case("gzip") {
        " gzip"
    } else {
        ""
    };

    let styled_device = style.cyan(&format!("[{device_tag}]"));
    let styled_stages = style.dim(&format!("({})", stages.join(" | ")));

    if status_upper == "UNCHANGED" {
        format!(
            "FlashFTC {styled_device} {styled_status} in {shown_total_ms}ms {styled_stages} - {} {op_word}",
            resp.op_mode_count,
        )
    } else {
        format!(
            "FlashFTC {styled_device} {styled_status} in {shown_total_ms}ms {styled_stages} - {kb:.1} KB{wire_tag}, {} {op_word}",
            resp.op_mode_count,
        )
    }
}

/// Formats base-APK drift warnings returned by `flashd` as a crisp, high-visibility plain-ASCII
/// block right below the deploy line. Returns `None` when `warnings` is empty.
pub fn format_warnings_block(
    warnings: &[String],
    module_path: &str,
    style: Style,
) -> Option<String> {
    if warnings.is_empty() {
        return None;
    }
    let clean_module = if module_path.trim().is_empty() {
        ":TeamCode"
    } else {
        module_path.trim()
    };
    let mut out = String::new();
    out.push_str(&style.bold_yellow(
        "WARNING: Full APK reinstall required (changes below cannot be hot-reloaded):",
    ));
    for w in warnings {
        let trimmed = w.trim();
        if !trimmed.is_empty() {
            out.push('\n');
            out.push_str(&format!("  {} {}", style.yellow("-"), style.yellow(trimmed)));
        }
    }
    out.push('\n');
    out.push_str(&format!(
        "  {} ./gradlew {clean_module}:installDebug  {}",
        style.bold("-> Run:"),
        style.dim("(or Run in Android Studio)"),
    ));
    Some(out)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[cfg(unix)]
    use std::os::unix::net::UnixListener;

    #[test]
    fn formats_delta_deploy_summary_crisply() {
        let resp = DaemonDeployResponse {
            ok: true,
            status: "APPLIED".into(),
            message: "Delta applied".into(),
            device: "USB: de55d91bca8a7af5 (Control Hub)".into(),
            serial: "de55d91bca8a7af5".into(),
            transport: "USB".into(),
            is_delta: true,
            delta_depth: 1,
            delta_fallback: false,
            compile_strategy: "incremental-kt".into(),
            compiled_files: vec!["HoodTest.kt".into()],
            changed_classes: 1,
            total_classes: 154,
            dex_bytes: 6554,
            wire_mode: "raw".into(),
            generation_id: "gen-2".into(),
            sha256: "abc".into(),
            op_mode_count: 12,
            tele_op_count: 10,
            auto_count: 2,
            scan_src_ms: 2,
            compile_ms: 68,
            abi_check_ms: 0,
            dex_ms: 12,
            transfer_ms: 8,
            hub_reload_ms: 21,
            dashboard_refresh_ms: 0,
            refreshed_dashboards: vec![],
            warnings: vec![],
            total_ms: 148,
            error: None,
            error_code: None,
            error_details: None,
            deploy_result: None,
        };
        let line = format_deploy_summary(&resp, 150);
        assert_eq!(
            line,
            "FlashFTC [USB: de55d91bca8a7af5] DELTA APPLIED in 148ms (src 2ms | kotlinc 68ms | d8 12ms | adb 8ms | hub 21ms) - 6.4 KB, 12 OpModes"
        );

        let mut with_dash = resp;
        with_dash.dashboard_refresh_ms = 4;
        with_dash.refreshed_dashboards = vec![
            "Panels(3)".into(),
            "Pedro(4)".into(),
            "FtcDashboard(2)".into(),
        ];
        let dash_line = format_deploy_summary(&with_dash, 150);
        assert_eq!(
            dash_line,
            "FlashFTC [USB: de55d91bca8a7af5] DELTA APPLIED in 148ms (src 2ms | kotlinc 68ms | d8 12ms | adb 8ms | hub 21ms | dash 4ms [Panels(3), Pedro(4), FtcDashboard(2)]) - 6.4 KB, 12 OpModes"
        );
    }

    #[test]
    fn daemon_deploy_response_parses_dashboard_telemetry_from_top_level_and_nested_deploy_result() {
        let top_level = parse_json(
            r#"{"ok":true,"status":"APPLIED","message":"ok","dashboardRefreshMs":5,"refreshedDashboards":["Panels(2)","Pedro(4)"]}"#,
        )
        .unwrap();
        let parsed_top = DaemonDeployResponse::from_json_value(&top_level).unwrap();
        assert_eq!(parsed_top.dashboard_refresh_ms, 5);
        assert_eq!(parsed_top.refreshed_dashboards, vec!["Panels(2)", "Pedro(4)"]);

        let nested_only = parse_json(
            r#"{"ok":true,"status":"APPLIED","message":"ok","deployResult":{"status":"APPLIED","message":"ok","dashboardRefreshMs":3,"refreshedDashboards":["FtcDashboard(1)"]}}"#,
        )
        .unwrap();
        let parsed_nested = DaemonDeployResponse::from_json_value(&nested_only).unwrap();
        assert_eq!(parsed_nested.dashboard_refresh_ms, 3);
        assert_eq!(parsed_nested.refreshed_dashboards, vec!["FtcDashboard(1)"]);
        assert!(parsed_nested.warnings.is_empty());
    }

    #[test]
    fn daemon_deploy_response_parses_warnings_and_formats_warning_block() {
        let raw = parse_json(
            r#"{"ok":true,"status":"APPLIED","message":"ok","warnings":["@Pinned class changed: org.firstinspires.ftc.teamcode.PoseStorage","res/ or assets/ changed: src/main/res/raw/readme.md"]}"#,
        )
        .unwrap();
        let parsed = DaemonDeployResponse::from_json_value(&raw).unwrap();
        assert_eq!(parsed.warnings.len(), 2);
        assert!(parsed.warnings[0].contains("PoseStorage"));
        assert!(parsed.warnings[1].contains("readme.md"));

        assert!(format_warnings_block(&[], ":TeamCode", Style::plain()).is_none());

        let plain = format_warnings_block(&parsed.warnings, ":TeamCode", Style::plain()).unwrap();
        assert!(!plain.contains('\x1b'));
        assert!(plain.contains("WARNING: Full APK reinstall required"));
        assert!(plain.contains("PoseStorage"));
        assert!(plain.contains("./gradlew :TeamCode:installDebug"));

        let ansi = format_warnings_block(&parsed.warnings, ":TeamCode", Style::ansi()).unwrap();
        assert!(ansi.contains("\x1b[1;33m"));
        assert!(ansi.contains("PoseStorage"));

        let mut req = DaemonDeployRequest {
            project_dir: "/tmp/proj".into(),
            toast: Some(false),
            ..Default::default()
        };
        assert!(req.to_json().contains("\"toast\":false"));
        req.toast = None;
        assert!(req.to_json().contains("\"toast\":null"));
    }

    #[test]
    fn discovers_ftc_project_from_nested_source_dir() {
        let tmp = env::temp_dir().join(format!("flashftc_proj_test_{}", std::process::id()));
        let nested = tmp.join("TeamCode").join("src").join("main").join("java");
        fs::create_dir_all(&nested).unwrap();

        let from_root = discover_ftc_project(Some(&tmp)).unwrap();
        assert_eq!(from_root.module_path, ":TeamCode");
        assert!(from_root.module_dir.ends_with("TeamCode"));

        let from_nested = discover_ftc_project(Some(&nested)).unwrap();
        assert_eq!(from_nested.root_dir, from_root.root_dir);
        assert_eq!(from_nested.module_dir, from_root.module_dir);

        let _ = fs::remove_dir_all(&tmp);
    }

    #[cfg(unix)]
    #[test]
    fn unix_socket_ipc_roundtrip_ping_deploy_status_stop() {
        let tmp = env::temp_dir().join(format!("flashftc_sock_test_{}", std::process::id()));
        let _ = fs::remove_dir_all(&tmp);
        fs::create_dir_all(&tmp).unwrap();
        let sock_path = tmp.join("flashd.sock");
        let listener = UnixListener::bind(&sock_path).unwrap();

        let server = thread::spawn(move || {
            for _ in 0..4 {
                let (mut stream, _) = listener.accept().unwrap();
                let mut reader = BufReader::new(stream.try_clone().unwrap());
                let mut line = String::new();
                reader.read_line(&mut line).unwrap();
                let req = parse_json(line.trim()).unwrap();
                let resp = match req.get_str("cmd").unwrap() {
                    "ping" => r#"{"ok":true,"cmd":"ping","pid":4242,"version":"0.3.0","uptimeMs":1234,"activeProjects":1,"idleTimeoutMs":1800000}"#,
                    "deploy" => {
                        assert_eq!(req.get_str("projectDir"), Some("/tmp/proj"));
                        assert_eq!(req.get_bool("forceFull"), Some(false));
                        r#"{"ok":true,"cmd":"deploy","status":"APPLIED","message":"ok","device":"USB: hub1","serial":"hub1","transport":"USB","isDelta":true,"deltaDepth":1,"deltaFallback":false,"compileStrategy":"incremental-kt","compiledFiles":["Op.kt"],"changedClasses":1,"totalClasses":50,"dexBytes":6144,"wireMode":"raw","generationId":"gen-2","sha256":"abcd","opModeCount":5,"teleOpCount":4,"autoCount":1,"scanSrcMs":1,"compileMs":40,"abiCheckMs":1,"dexMs":9,"transferMs":5,"hubReloadMs":15,"totalMs":71,"error":null,"errorCode":null,"errorDetails":null}"#
                    }
                    "status" => r#"{"ok":true,"cmd":"status","pid":4242,"version":"0.3.0","socketPath":"/tmp/flashd.sock","uptimeMs":5000,"idleMs":100,"idleTimeoutMs":1800000,"sessions":[{"projectDir":"/tmp/proj","activeGenerationId":"gen-2","deltaDepth":1}]}"#,
                    "stop" => r#"{"ok":true,"cmd":"stop","message":"Shutting down flashd"}"#,
                    other => panic!("unexpected daemon cmd: {other}"),
                };
                stream.write_all(resp.as_bytes()).unwrap();
                stream.write_all(b"\n").unwrap();
                stream.flush().unwrap();
            }
        });

        let client = DaemonClient::with_socket_path(sock_path.clone());
        let pong = client.ping().unwrap();
        assert_eq!(pong.pid, 4242);
        assert_eq!(pong.version, "0.3.0");

        let deploy_req = DaemonDeployRequest {
            project_dir: "/tmp/proj".into(),
            ..Default::default()
        };
        let deploy_resp = client.deploy(&deploy_req).unwrap();
        assert!(deploy_resp.ok);
        assert!(deploy_resp.is_delta);
        assert_eq!(deploy_resp.total_ms, 71);
        assert_eq!(deploy_resp.op_mode_count, 5);

        let st = client.status("").unwrap();
        assert_eq!(st.pid, 4242);
        assert_eq!(st.sessions_count, 1);
        assert_eq!(st.sessions[0].delta_depth, 1);

        let stop_msg = client.stop().unwrap();
        assert!(stop_msg.contains("Shutting down"));

        server.join().unwrap();
        let _ = fs::remove_dir_all(&tmp);
    }

    #[test]
    fn formats_unchanged_fallback_javac_and_gzip_summaries() {
        let mut resp = DaemonDeployResponse {
            ok: true,
            status: "UNCHANGED".into(),
            message: "No changes".into(),
            device: "USB: hub1".into(),
            serial: "hub1".into(),
            transport: "USB".into(),
            is_delta: false,
            delta_depth: 0,
            delta_fallback: false,
            compile_strategy: "none".into(),
            compiled_files: vec![],
            changed_classes: 0,
            total_classes: 100,
            dex_bytes: 0,
            wire_mode: "raw".into(),
            generation_id: "gen-1".into(),
            sha256: "abc".into(),
            op_mode_count: 1,
            tele_op_count: 1,
            auto_count: 0,
            scan_src_ms: 1,
            compile_ms: 0,
            abi_check_ms: 0,
            dex_ms: 0,
            transfer_ms: 0,
            hub_reload_ms: 0,
            dashboard_refresh_ms: 0,
            refreshed_dashboards: vec![],
            warnings: vec![],
            total_ms: 3,
            error: None,
            error_code: None,
            error_details: None,
            deploy_result: None,
        };
        let unchanged = format_deploy_summary(&resp, 5);
        assert!(unchanged.contains("UNCHANGED in 3ms"));
        assert!(unchanged.contains("1 OpMode"));
        assert!(!unchanged.contains("1 OpModes"));

        resp.status = "APPLIED".into();
        resp.delta_fallback = true;
        resp.compile_strategy = "incremental-java".into();
        resp.dex_bytes = 20480;
        resp.wire_mode = "gzip".into();
        resp.op_mode_count = 12;
        let fallback = format_deploy_summary(&resp, 99);
        assert!(fallback.contains("FULL APPLIED (fallback)"));
        assert!(fallback.contains("javac 0ms"));
        assert!(fallback.contains("20.0 KB gzip"));
    }

    #[cfg(unix)]
    #[test]
    fn ensure_running_fails_fast_when_daemon_exits_on_startup() {
        use std::os::unix::fs::PermissionsExt;

        let tmp = env::temp_dir().join(format!("flashftc_failfast_test_{}", std::process::id()));
        let _ = fs::remove_dir_all(&tmp);
        fs::create_dir_all(&tmp).unwrap();

        let fake_daemon = tmp.join("fake-flashd.sh");
        fs::write(&fake_daemon, "#!/bin/sh\necho 'boom: missing JAVA_HOME' >&2\nexit 2\n")
            .unwrap();
        fs::set_permissions(&fake_daemon, fs::Permissions::from_mode(0o755)).unwrap();

        let mut client = DaemonClient::with_socket_path(tmp.join("flashd.sock"));
        client.explicit_daemon_bin = Some(fake_daemon);
        client.startup_timeout = Duration::from_secs(5);

        let t0 = Instant::now();
        let err = client.ensure_running().unwrap_err();
        assert!(t0.elapsed() < Duration::from_secs(2), "should fail fast, took {:?}", t0.elapsed());
        assert!(err.message.contains("exited immediately"));
        assert!(err
            .details
            .as_deref()
            .unwrap_or("")
            .contains("boom: missing JAVA_HOME"));

        let _ = fs::remove_dir_all(&tmp);
    }
}
