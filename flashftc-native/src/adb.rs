//! Pure-Rust Android Debug Bridge (ADB) Smart Socket client and native HTTP/1.1
//! tunnel over `host:transport:<serial>` + `tcp:<port>`.
//!
//! Zero external crates: uses only `std::net::TcpStream` with `TCP_NODELAY = true`
//! and lazy `adb start-server` fallback on `ConnectionRefused`.

use std::env;
use std::fmt;
use std::io::{self, BufRead, BufReader, BufWriter, Read, Write};
use std::net::{Ipv4Addr, TcpStream, ToSocketAddrs};
use std::path::{Path, PathBuf};
use std::process::{Command, Stdio};
use std::sync::Arc;
use std::thread;
use std::time::{Duration, Instant};

use crate::protocol::{
    encode_deploy_frame_header, DeployResult, DeployStatus, FlashManifest, RuntimeStatus,
    DEFAULT_ADB_HOST, DEFAULT_ADB_PORT, DEFAULT_SERVER_PORT, DEFAULT_WIFI_ADB_PORT,
    DEFAULT_WIFI_HOST, ROBOT_CONTROLLER_PACKAGE, STAGED_SDCARD_DIR,
};

const MAX_ADB_PAYLOAD_LEN: usize = 16 * 1024 * 1024;
const MAX_HTTP_HEADER_LINE: usize = 8 * 1024;
const MAX_HTTP_HEADERS: usize = 128;
const MAX_HTTP_BODY_LEN: usize = 64 * 1024 * 1024;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum TransportType {
    Usb,
    Wifi,
}

impl TransportType {
    pub fn as_str(self) -> &'static str {
        match self {
            TransportType::Usb => "USB",
            TransportType::Wifi => "WIFI",
        }
    }
}

impl fmt::Display for TransportType {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(self.as_str())
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ConnectionMode {
    Auto,
    Usb,
    Wifi,
    Serial,
}

impl ConnectionMode {
    pub fn parse(value: &str) -> Result<Self, String> {
        match value.trim().to_ascii_uppercase().as_str() {
            "" | "AUTO" => Ok(ConnectionMode::Auto),
            "USB" | "WIRED" => Ok(ConnectionMode::Usb),
            "WIFI" | "WI-FI" | "TCP" | "WIRELESS" => Ok(ConnectionMode::Wifi),
            "SERIAL" => Ok(ConnectionMode::Serial),
            other => Err(format!(
                "Unsupported connection mode '{other}'. Expected one of: AUTO, USB, WIFI, SERIAL"
            )),
        }
    }

    pub fn as_str(self) -> &'static str {
        match self {
            ConnectionMode::Auto => "AUTO",
            ConnectionMode::Usb => "USB",
            ConnectionMode::Wifi => "WIFI",
            ConnectionMode::Serial => "SERIAL",
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct AdbDevice {
    pub serial: String,
    pub state: String,
    pub transport: TransportType,
    pub model: Option<String>,
    pub product: Option<String>,
    pub device: Option<String>,
    pub usb_port: Option<String>,
    pub transport_id: Option<String>,
}

impl AdbDevice {
    pub fn is_online(&self) -> bool {
        self.state == "device"
    }

    pub fn is_emulator(&self) -> bool {
        self.serial.starts_with("emulator-")
    }

    pub fn is_control_hub(&self) -> bool {
        let mut combined = String::new();
        for part in [&self.model, &self.product, &self.device].into_iter().flatten() {
            if !combined.is_empty() {
                combined.push(' ');
            }
            combined.push_str(part);
        }
        let lower = combined.to_ascii_lowercase();
        lower.contains("control_hub")
            || lower.contains("control hub")
            || lower.contains("controlhub")
            || lower.contains("rev_control")
            || lower.contains("ch_v1")
            || lower.contains("ch_v2")
            || lower.contains("rk3328")
            || lower.contains("dragonboard")
            || self.serial == format!("{DEFAULT_WIFI_HOST}:{DEFAULT_WIFI_ADB_PORT}")
    }

    pub fn display_name(&self) -> String {
        let clean_model = self
            .model
            .as_deref()
            .map(format_device_model)
            .filter(|s| !s.is_empty())
            .or_else(|| self.device.clone().filter(|s| !s.is_empty()))
            .unwrap_or_else(|| "Android Device".to_owned());
        format!("{}: {} ({clean_model})", self.transport, self.serial)
    }
}

/// Formats an ADB `host:devices-l` `model:` string for human display.
///
/// Android's `adbd` sanitizes spaces and punctuation (such as `.`) in `ro.product.model`
/// into underscores (`"Control Hub v1.0"` -> `"Control_Hub_v1_0"`). This restores
/// version-like underscore sequences (`v1_0` -> `v1.0`, `v2_1_3` -> `v2.1.3`) while
/// converting word-separator underscores into spaces (`Pixel_7_Pro` -> `Pixel 7 Pro`).
pub fn format_device_model(raw: &str) -> String {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return String::new();
    }
    let parts: Vec<&str> = trimmed.split('_').filter(|p| !p.is_empty()).collect();
    if parts.is_empty() {
        return String::new();
    }

    let mut out = String::with_capacity(trimmed.len());
    let mut in_version_chain = false;

    for (i, part) in parts.iter().enumerate() {
        let is_all_digits = !part.is_empty() && part.bytes().all(|b| b.is_ascii_digit());
        if i > 0 {
            if in_version_chain && is_all_digits {
                out.push('.');
            } else {
                out.push(' ');
            }
        }
        out.push_str(part);

        if is_version_head(part) {
            in_version_chain = true;
        } else if !(in_version_chain && is_all_digits) {
            in_version_chain = false;
        }
    }
    out
}

fn is_version_head(part: &str) -> bool {
    let bytes = part.as_bytes();
    if bytes.len() < 2 || !matches!(bytes[0], b'v' | b'V') {
        return false;
    }
    let rest = &part[1..];
    !rest.is_empty()
        && rest
            .split('.')
            .all(|seg| !seg.is_empty() && seg.bytes().all(|b| b.is_ascii_digit()))
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct HubInfo {
    pub device: AdbDevice,
    pub android_release: String,
    pub sdk_int: i32,
    pub cpu_abi: String,
    pub wlan_ip: Option<String>,
    pub adb_tcp_port: Option<u16>,
    pub robot_controller_installed: bool,
    pub robot_controller_running: bool,
    pub robot_controller_pid: Option<u32>,
}

#[derive(Debug, Clone)]
pub struct ConnectionConfig {
    pub mode: ConnectionMode,
    pub serial: Option<String>,
    pub wifi_host: String,
    pub wifi_port: u16,
    pub auto_connect_wifi: bool,
    pub prefer_usb: bool,
    pub server_port: u16,
    pub connect_timeout: Duration,
    pub read_timeout: Duration,
    pub adb_host: String,
    pub adb_port: u16,
    pub adb_path: Option<String>,
}

impl Default for ConnectionConfig {
    fn default() -> Self {
        Self {
            mode: ConnectionMode::Auto,
            serial: None,
            wifi_host: DEFAULT_WIFI_HOST.to_owned(),
            wifi_port: DEFAULT_WIFI_ADB_PORT,
            auto_connect_wifi: true,
            prefer_usb: true,
            server_port: DEFAULT_SERVER_PORT,
            connect_timeout: Duration::from_secs(5),
            read_timeout: Duration::from_secs(30),
            adb_host: DEFAULT_ADB_HOST.to_owned(),
            adb_port: DEFAULT_ADB_PORT,
            adb_path: None,
        }
    }
}

impl ConnectionConfig {
    pub fn wifi_address(&self) -> String {
        format!("{}:{}", self.wifi_host, self.wifi_port)
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum AdbError {
    Connection(String),
    Protocol(String),
    DeviceTcpUnreachable {
        serial: String,
        port: u16,
        detail: String,
    },
    ServerUnreachable {
        serial: String,
        port: u16,
        detail: String,
    },
    Io(String),
}

impl fmt::Display for AdbError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            AdbError::Connection(msg) => f.write_str(msg),
            AdbError::Protocol(msg) => f.write_str(msg),
            AdbError::DeviceTcpUnreachable {
                serial,
                port,
                detail,
            } => write!(f, "ADB tcp:{port} unreachable on {serial}: {detail}"),
            AdbError::ServerUnreachable {
                serial,
                port,
                detail,
            } => write!(
                f,
                "FlashFTC runtime server (127.0.0.1:{port}) is not reachable on {serial}: {detail}"
            ),
            AdbError::Io(msg) => f.write_str(msg),
        }
    }
}

impl std::error::Error for AdbError {}

pub type ServerStarter = Arc<dyn Fn(&str, u16, Option<&str>) -> Result<(), AdbError> + Send + Sync>;

#[derive(Clone)]
pub struct AdbClient {
    pub host: String,
    pub port: u16,
    pub connect_timeout: Duration,
    pub read_timeout: Duration,
    pub explicit_adb_path: Option<String>,
    server_starter: Option<ServerStarter>,
}

impl fmt::Debug for AdbClient {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("AdbClient")
            .field("host", &self.host)
            .field("port", &self.port)
            .field("connect_timeout", &self.connect_timeout)
            .field("read_timeout", &self.read_timeout)
            .field("explicit_adb_path", &self.explicit_adb_path)
            .finish()
    }
}

impl Default for AdbClient {
    fn default() -> Self {
        Self::new(DEFAULT_ADB_HOST, DEFAULT_ADB_PORT)
    }
}

impl AdbClient {
    pub fn new(host: impl Into<String>, port: u16) -> Self {
        Self {
            host: host.into(),
            port,
            connect_timeout: Duration::from_secs(5),
            read_timeout: Duration::from_secs(30),
            explicit_adb_path: None,
            server_starter: None,
        }
    }

    pub fn from_config(config: &ConnectionConfig) -> Self {
        Self {
            host: config.adb_host.clone(),
            port: config.adb_port,
            connect_timeout: config.connect_timeout,
            read_timeout: config.read_timeout,
            explicit_adb_path: config.adb_path.clone(),
            server_starter: None,
        }
    }

    pub fn with_server_starter(mut self, starter: ServerStarter) -> Self {
        self.server_starter = Some(starter);
        self
    }

    pub fn server_version(&self) -> Result<u32, AdbError> {
        let mut stream = self.open_socket(self.read_timeout)?;
        send_request(&mut stream, "host:version")?;
        read_status(&mut stream, "host:version")?;
        let hex = read_length_prefixed_string(&mut stream)?;
        u32::from_str_radix(hex.trim(), 16).map_err(|_| {
            AdbError::Protocol(format!("Malformed hex ADB server version: '{hex}'"))
        })
    }

    pub fn list_devices(&self) -> Result<Vec<AdbDevice>, AdbError> {
        let mut stream = self.open_socket(self.read_timeout)?;
        send_request(&mut stream, "host:devices-l")?;
        read_status(&mut stream, "host:devices-l")?;
        let raw = read_length_prefixed_string(&mut stream)?;
        Ok(parse_device_list(&raw))
    }

    pub fn connect_wifi(&self, address: &str) -> Result<String, AdbError> {
        let timeout = self.connect_timeout.max(Duration::from_secs(5));
        let mut stream = self.open_socket(timeout)?;
        let cmd = format!("host:connect:{address}");
        send_request(&mut stream, &cmd)?;
        read_status(&mut stream, &cmd)?;
        let response = read_length_prefixed_string(&mut stream)?.trim().to_owned();
        let lower = response.to_ascii_lowercase();
        if lower.starts_with("cannot ")
            || lower.starts_with("unable ")
            || lower.starts_with("failed ")
            || lower.contains("refused")
            || lower.contains("timed out")
        {
            return Err(AdbError::Connection(format!(
                "Wi-Fi ADB connect to {address} failed: {response}"
            )));
        }
        Ok(response)
    }

    pub fn disconnect_wifi(&self, address: Option<&str>) -> Result<String, AdbError> {
        let cmd = match address {
            Some(a) if !a.trim().is_empty() => format!("host:disconnect:{}", a.trim()),
            _ => "host:disconnect:".to_owned(),
        };
        let mut stream = self.open_socket(self.read_timeout)?;
        send_request(&mut stream, &cmd)?;
        read_status(&mut stream, &cmd)?;
        Ok(read_length_prefixed_string(&mut stream)?.trim().to_owned())
    }

    pub fn enable_tcpip(&self, serial: &str, tcp_port: u16) -> Result<String, AdbError> {
        let mut stream = self.open_transport_socket(serial, self.read_timeout)?;
        let cmd = format!("tcpip:{tcp_port}");
        send_request(&mut stream, &cmd)?;
        read_status(&mut stream, &cmd)?;
        let mut buf = Vec::new();
        stream
            .take(64 * 1024)
            .read_to_end(&mut buf)
            .map_err(|e| AdbError::Io(format!("Failed reading tcpip response: {e}")))?;
        Ok(String::from_utf8_lossy(&buf).trim().to_owned())
    }

    pub fn shell(&self, serial: &str, command: &str) -> Result<String, AdbError> {
        self.shell_with_timeout(serial, command, self.read_timeout)
    }

    pub fn shell_with_timeout(
        &self,
        serial: &str,
        command: &str,
        timeout: Duration,
    ) -> Result<String, AdbError> {
        let mut stream = self.open_transport_socket(serial, timeout)?;
        let cmd = format!("shell:{command}");
        send_request(&mut stream, &cmd)?;
        read_status(&mut stream, &cmd)?;
        let mut buf = Vec::new();
        stream
            .take(MAX_ADB_PAYLOAD_LEN as u64)
            .read_to_end(&mut buf)
            .map_err(|e| AdbError::Io(format!("ADB shell read failed on {serial}: {e}")))?;
        Ok(String::from_utf8_lossy(&buf).into_owned())
    }

    /// Opens a raw bidirectional TCP stream directly tunneled through ADB to
    /// `127.0.0.1:<remote_port>` on `<serial>`.
    pub fn open_device_tcp(
        &self,
        serial: &str,
        remote_port: u16,
        read_timeout: Duration,
    ) -> Result<TcpStream, AdbError> {
        let mut stream = self.open_transport_socket(serial, read_timeout)?;
        let cmd = format!("tcp:{remote_port}");
        if let Err(e) = send_request(&mut stream, &cmd) {
            return Err(AdbError::DeviceTcpUnreachable {
                serial: serial.to_owned(),
                port: remote_port,
                detail: e.to_string(),
            });
        }
        match read_status(&mut stream, &cmd) {
            Ok(()) => Ok(stream),
            Err(e) => Err(AdbError::DeviceTcpUnreachable {
                serial: serial.to_owned(),
                port: remote_port,
                detail: e.to_string(),
            }),
        }
    }

    pub fn resolve_target(&self, config: &ConnectionConfig) -> Result<AdbDevice, AdbError> {
        self.resolve_target_inner(config, None)
    }

    /// Resolves the target Control Hub using an already-fetched `host:devices-l` list
    /// to avoid a redundant ADB roundtrip (used by `flash doctor`).
    pub fn resolve_target_with_devices(
        &self,
        config: &ConnectionConfig,
        devices: Vec<AdbDevice>,
    ) -> Result<AdbDevice, AdbError> {
        self.resolve_target_inner(config, Some(devices))
    }

    fn resolve_target_inner(
        &self,
        config: &ConnectionConfig,
        cached_devices: Option<Vec<AdbDevice>>,
    ) -> Result<AdbDevice, AdbError> {
        match config.mode {
            ConnectionMode::Serial => self.resolve_explicit_serial(config, cached_devices),
            ConnectionMode::Usb => self.resolve_usb(cached_devices),
            ConnectionMode::Wifi => self.resolve_wifi(config, cached_devices),
            ConnectionMode::Auto => self.resolve_auto(config, cached_devices),
        }
    }

    fn resolve_explicit_serial(
        &self,
        config: &ConnectionConfig,
        cached_devices: Option<Vec<AdbDevice>>,
    ) -> Result<AdbDevice, AdbError> {
        let target_serial = config.serial.as_deref().unwrap_or("").trim();
        if target_serial.is_empty() {
            return Err(AdbError::Connection(
                "ConnectionMode::Serial requires a non-empty --serial value.".to_owned(),
            ));
        }
        let mut devices = match cached_devices {
            Some(d) => d,
            None => self.list_devices()?,
        };
        let mut matched = devices.iter().find(|d| d.serial == target_serial).cloned();
        if matched.as_ref().map(|d| !d.is_online()).unwrap_or(true) && target_serial.contains(':') {
            self.connect_wifi(target_serial)?;
            devices = self.list_devices()?;
            matched = devices.iter().find(|d| d.serial == target_serial).cloned();
        }
        let dev = matched.ok_or_else(|| {
            AdbError::Connection(format!(
                "Target ADB serial '{target_serial}' not found. Connected devices: {}",
                format_devices(&devices)
            ))
        })?;
        if !dev.is_online() {
            return Err(AdbError::Connection(format!(
                "Target ADB device '{}' is not online (state={}).",
                dev.serial, dev.state
            )));
        }
        Ok(dev)
    }

    fn resolve_usb(&self, cached_devices: Option<Vec<AdbDevice>>) -> Result<AdbDevice, AdbError> {
        let devices = match cached_devices {
            Some(d) => d,
            None => self.list_devices()?,
        };
        let online_usb: Vec<AdbDevice> = devices
            .iter()
            .filter(|d| d.transport == TransportType::Usb && d.is_online())
            .cloned()
            .collect();
        if online_usb.is_empty() {
            let offline_usb: Vec<AdbDevice> = devices
                .into_iter()
                .filter(|d| d.transport == TransportType::Usb)
                .collect();
            let hint = if !offline_usb.is_empty() {
                format!(
                    " Found offline/unauthorized USB devices: {}.",
                    format_devices(&offline_usb)
                )
            } else {
                " Check USB cable and Linux udev rules (REV Control Hub VID:PID 2207:0011)."
                    .to_owned()
            };
            return Err(AdbError::Connection(format!(
                "No online wired USB FTC device found.{hint}"
            )));
        }
        Ok(self.pick_best_ftc_device(&online_usb))
    }

    fn resolve_wifi(
        &self,
        config: &ConnectionConfig,
        cached_devices: Option<Vec<AdbDevice>>,
    ) -> Result<AdbDevice, AdbError> {
        let address = config.wifi_address();
        let mut devices = match cached_devices {
            Some(d) => d,
            None => self.list_devices()?,
        };
        if let Some(existing) = devices
            .iter()
            .find(|d| d.serial == address && d.is_online())
            .cloned()
        {
            return Ok(existing);
        }
        if devices.iter().any(|d| d.serial == address && !d.is_online()) {
            let _ = self.disconnect_wifi(Some(&address));
        }
        self.connect_wifi(&address)?;
        devices = self.list_devices()?;
        devices
            .iter()
            .find(|d| d.serial == address && d.is_online())
            .cloned()
            .ok_or_else(|| {
                AdbError::Connection(format!(
                    "Connected to {address}, but device did not come online. Devices: {}",
                    format_devices(&devices)
                ))
            })
    }

    fn resolve_auto(
        &self,
        config: &ConnectionConfig,
        cached_devices: Option<Vec<AdbDevice>>,
    ) -> Result<AdbDevice, AdbError> {
        let devices = match cached_devices {
            Some(d) => d,
            None => self.list_devices()?,
        };
        let online_usb: Vec<AdbDevice> = devices
            .iter()
            .filter(|d| d.transport == TransportType::Usb && d.is_online())
            .cloned()
            .collect();
        let online_wifi: Vec<AdbDevice> = devices
            .iter()
            .filter(|d| d.transport == TransportType::Wifi && d.is_online())
            .cloned()
            .collect();
        let usb_hubs: Vec<AdbDevice> = online_usb
            .iter()
            .filter(|d| d.is_control_hub())
            .cloned()
            .collect();
        let wifi_hubs: Vec<AdbDevice> = online_wifi
            .iter()
            .filter(|d| d.is_control_hub())
            .cloned()
            .collect();

        if config.prefer_usb {
            if let Some(d) = usb_hubs.first() {
                return Ok(d.clone());
            }
            if !online_usb.is_empty() && wifi_hubs.is_empty() {
                return Ok(self.pick_best_ftc_device(&online_usb));
            }
            if let Some(d) = wifi_hubs.first() {
                return Ok(d.clone());
            }
            if !online_usb.is_empty() {
                return Ok(self.pick_best_ftc_device(&online_usb));
            }
            if !online_wifi.is_empty() {
                return Ok(self.pick_best_ftc_device(&online_wifi));
            }
        } else {
            if let Some(d) = wifi_hubs.first() {
                return Ok(d.clone());
            }
            if !online_wifi.is_empty() && usb_hubs.is_empty() {
                return Ok(self.pick_best_ftc_device(&online_wifi));
            }
            if let Some(d) = usb_hubs.first() {
                return Ok(d.clone());
            }
            if !online_wifi.is_empty() {
                return Ok(self.pick_best_ftc_device(&online_wifi));
            }
            if !online_usb.is_empty() {
                return Ok(self.pick_best_ftc_device(&online_usb));
            }
        }

        if config.auto_connect_wifi {
            return self
                .resolve_wifi(config, Some(devices))
                .map_err(|wifi_err| {
                    AdbError::Connection(format!(
                        "No wired USB device found and automatic Wi-Fi ADB connect to {} failed: {wifi_err}",
                        config.wifi_address()
                    ))
                });
        }

        Err(AdbError::Connection(format!(
            "No online ADB devices found. Plug in the Control Hub over USB or enable Wi-Fi ADB ({}).",
            config.wifi_address()
        )))
    }

    fn pick_best_ftc_device(&self, candidates: &[AdbDevice]) -> AdbDevice {
        if candidates.len() == 1 {
            return candidates[0].clone();
        }
        if let Some(hub) = candidates.iter().find(|d| d.is_control_hub()) {
            return hub.clone();
        }
        let physical: Vec<&AdbDevice> = candidates.iter().filter(|d| !d.is_emulator()).collect();
        if physical.len() == 1 {
            return physical[0].clone();
        }
        let search_order: Vec<&AdbDevice> = if !physical.is_empty() {
            physical
        } else {
            candidates.iter().collect()
        };
        let pkg_cmd = build_fast_pkg_probe_cmd();
        for candidate in &search_order {
            if let Ok(out) = self.shell(&candidate.serial, &pkg_cmd) {
                if is_rc_package_present(&out) {
                    return (*candidate).clone();
                }
            }
        }
        search_order[0].clone()
    }

    pub fn inspect_hub(&self, device: &AdbDevice) -> Result<HubInfo, AdbError> {
        let script = build_hub_inspect_script();
        let output = self.shell(&device.serial, &script)?;
        let (mut info, needs_pm_fallback) = parse_hub_inspect_output(device, &output);
        if needs_pm_fallback && !info.robot_controller_installed {
            let pm_cmd = format!("pm path {ROBOT_CONTROLLER_PACKAGE} 2>/dev/null");
            if let Ok(pm_out) = self.shell(&device.serial, &pm_cmd) {
                if is_rc_package_present(&pm_out) {
                    info.robot_controller_installed = true;
                }
            }
        }
        Ok(info)
    }

    pub fn enable_wifi_adb_from_usb(
        &self,
        usb_serial: Option<&str>,
        port: u16,
        connect_immediately: bool,
    ) -> Result<(String, Option<AdbDevice>), AdbError> {
        let usb_device = if let Some(serial) = usb_serial {
            let cfg = ConnectionConfig {
                mode: ConnectionMode::Serial,
                serial: Some(serial.to_owned()),
                ..Default::default()
            };
            self.resolve_explicit_serial(&cfg, None)?
        } else {
            self.resolve_usb(None)?
        };

        let info = self.inspect_hub(&usb_device)?;
        let ip = info
            .wlan_ip
            .unwrap_or_else(|| DEFAULT_WIFI_HOST.to_owned());

        if info.adb_tcp_port != Some(port) {
            self.enable_tcpip(&usb_device.serial, port)?;
            thread::sleep(Duration::from_millis(1200));
        }

        let address = format!("{ip}:{port}");
        let wifi_dev = if connect_immediately {
            let cfg = ConnectionConfig {
                mode: ConnectionMode::Wifi,
                wifi_host: ip,
                wifi_port: port,
                ..Default::default()
            };
            self.resolve_wifi(&cfg, None).ok()
        } else {
            None
        };
        Ok((address, wifi_dev))
    }

    fn open_transport_socket(&self, serial: &str, timeout: Duration) -> Result<TcpStream, AdbError> {
        let mut stream = self.open_socket(timeout)?;
        let cmd = format!("host:transport:{serial}");
        send_request(&mut stream, &cmd)?;
        read_status(&mut stream, &cmd)?;
        Ok(stream)
    }

    fn open_socket(&self, read_timeout: Duration) -> Result<TcpStream, AdbError> {
        match self.connect_socket_once(read_timeout) {
            Ok(s) => Ok(s),
            Err(e) if e.kind() == io::ErrorKind::ConnectionRefused => {
                self.ensure_server_running()?;
                self.connect_socket_once(read_timeout).map_err(|retry_err| {
                    AdbError::Connection(format!(
                        "Could not connect to ADB server at {}:{} after starting ADB server: {retry_err}",
                        self.host, self.port
                    ))
                })
            }
            Err(e) => Err(AdbError::Connection(format!(
                "Could not connect to ADB server at {}:{}: {e}",
                self.host, self.port
            ))),
        }
    }

    fn connect_socket_once(&self, read_timeout: Duration) -> io::Result<TcpStream> {
        let addr_str = format!("{}:{}", self.host, self.port);
        let addrs: Vec<_> = addr_str.to_socket_addrs()?.collect();
        if addrs.is_empty() {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                format!("Could not resolve ADB address '{addr_str}'"),
            ));
        }
        let mut last_err = None;
        for addr in addrs {
            match TcpStream::connect_timeout(&addr, self.connect_timeout) {
                Ok(stream) => {
                    let _ = stream.set_nodelay(true);
                    let _ = stream.set_read_timeout(Some(read_timeout));
                    let _ = stream.set_write_timeout(Some(read_timeout));
                    return Ok(stream);
                }
                Err(e) => last_err = Some(e),
            }
        }
        Err(last_err.unwrap_or_else(|| {
            io::Error::new(io::ErrorKind::ConnectionRefused, "ADB connect failed")
        }))
    }

    fn ensure_server_running(&self) -> Result<(), AdbError> {
        if let Some(starter) = &self.server_starter {
            return starter(&self.host, self.port, self.explicit_adb_path.as_deref());
        }
        default_ensure_adb_server(&self.host, self.port, self.explicit_adb_path.as_deref())
    }
}

pub fn find_adb_binary(explicit_path: Option<&str>) -> Option<PathBuf> {
    let exe_name = if cfg!(windows) { "adb.exe" } else { "adb" };

    if let Some(p) = explicit_path {
        let trimmed = p.trim();
        if !trimmed.is_empty() {
            let pb = PathBuf::from(trimmed);
            if pb.is_file() {
                return Some(pb);
            }
        }
    }

    let mut candidates = Vec::new();
    for env_key in ["ANDROID_HOME", "ANDROID_SDK_ROOT"] {
        if let Ok(sdk) = env::var(env_key) {
            if !sdk.trim().is_empty() {
                candidates.push(Path::new(&sdk).join("platform-tools").join(exe_name));
            }
        }
    }

    if let Ok(path_env) = env::var("PATH") {
        for dir in env::split_paths(&path_env) {
            if !dir.as_os_str().is_empty() {
                candidates.push(dir.join(exe_name));
            }
        }
    }

    if let Some(home) = home_dir() {
        if cfg!(windows) {
            if let Ok(local) = env::var("LOCALAPPDATA") {
                candidates.push(
                    Path::new(&local)
                        .join("Android")
                        .join("Sdk")
                        .join("platform-tools")
                        .join(exe_name),
                );
            }
            candidates.push(
                home.join("AppData")
                    .join("Local")
                    .join("Android")
                    .join("Sdk")
                    .join("platform-tools")
                    .join(exe_name),
            );
        } else {
            candidates.push(home.join("Android/Sdk/platform-tools").join(exe_name));
            candidates.push(home.join("Library/Android/sdk/platform-tools").join(exe_name));
        }
    }

    if !cfg!(windows) {
        candidates.push(PathBuf::from("/usr/lib/android-sdk/platform-tools/adb"));
        candidates.push(PathBuf::from("/usr/bin/adb"));
        candidates.push(PathBuf::from("/usr/local/bin/adb"));
        candidates.push(PathBuf::from("/opt/homebrew/bin/adb"));
    }

    candidates.into_iter().find(|p| p.is_file())
}

pub fn home_dir() -> Option<PathBuf> {
    env::var_os("HOME")
        .or_else(|| env::var_os("USERPROFILE"))
        .map(PathBuf::from)
        .filter(|p| !p.as_os_str().is_empty())
}

fn default_ensure_adb_server(
    host: &str,
    port: u16,
    explicit_path: Option<&str>,
) -> Result<(), AdbError> {
    if host != "127.0.0.1" && host != "localhost" && host != "::1" {
        return Err(AdbError::Connection(format!(
            "ADB server at {host}:{port} is unreachable and cannot be auto-started remotely."
        )));
    }

    let adb_bin = find_adb_binary(explicit_path).ok_or_else(|| {
        AdbError::Connection(format!(
            "ADB server is not running on {host}:{port} and 'adb' executable could not be found. \
             Install Android platform-tools or set ANDROID_HOME."
        ))
    })?;

    let mut child = Command::new(&adb_bin)
        .arg("-P")
        .arg(port.to_string())
        .arg("start-server")
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped())
        .spawn()
        .map_err(|e| {
            AdbError::Connection(format!(
                "Failed to spawn '{} start-server': {e}",
                adb_bin.display()
            ))
        })?;

    let deadline = Instant::now() + Duration::from_secs(15);
    loop {
        match child.try_wait() {
            Ok(Some(status)) => {
                if status.success() {
                    return Ok(());
                }
                let mut err_text = String::new();
                if let Some(mut stderr) = child.stderr.take() {
                    let _ = stderr.read_to_string(&mut err_text);
                }
                return Err(AdbError::Connection(format!(
                    "Failed to start ADB server (exit={status}): {}",
                    err_text.trim()
                )));
            }
            Ok(None) => {
                if Instant::now() >= deadline {
                    let _ = child.kill();
                    let _ = child.wait();
                    return Err(AdbError::Connection(format!(
                        "Timed out starting ADB server via {}",
                        adb_bin.display()
                    )));
                }
                thread::sleep(Duration::from_millis(25));
            }
            Err(e) => {
                return Err(AdbError::Connection(format!(
                    "Failed waiting for adb start-server: {e}"
                )));
            }
        }
    }
}

pub fn encode_adb_request(command: &str) -> Result<Vec<u8>, AdbError> {
    let payload = command.as_bytes();
    if payload.len() > 0xFFFF {
        return Err(AdbError::Protocol(format!(
            "ADB command exceeds 65535 bytes: {}",
            payload.len()
        )));
    }
    const HEX: &[u8; 16] = b"0123456789abcdef";
    let len = payload.len();
    let mut frame = Vec::with_capacity(4 + len);
    frame.push(HEX[(len >> 12) & 0xF]);
    frame.push(HEX[(len >> 8) & 0xF]);
    frame.push(HEX[(len >> 4) & 0xF]);
    frame.push(HEX[len & 0xF]);
    frame.extend_from_slice(payload);
    Ok(frame)
}

fn send_request(stream: &mut TcpStream, command: &str) -> Result<(), AdbError> {
    let frame = encode_adb_request(command)?;
    stream
        .write_all(&frame)
        .map_err(|e| AdbError::Io(format!("ADB write failed for '{command}': {e}")))?;
    stream
        .flush()
        .map_err(|e| AdbError::Io(format!("ADB flush failed for '{command}': {e}")))?;
    Ok(())
}

fn read_status(stream: &mut TcpStream, context: &str) -> Result<(), AdbError> {
    let mut status = [0u8; 4];
    stream.read_exact(&mut status).map_err(|e| {
        AdbError::Protocol(format!("Unexpected EOF reading ADB status for '{context}': {e}"))
    })?;
    match &status {
        b"OKAY" => Ok(()),
        b"FAIL" => {
            let msg = read_length_prefixed_string(stream)
                .unwrap_or_else(|_| "unknown ADB failure".to_owned());
            Err(AdbError::Protocol(format!(
                "ADB command '{context}' failed: {msg}"
            )))
        }
        other => Err(AdbError::Protocol(format!(
            "Unexpected ADB status '{}' for command '{context}'",
            String::from_utf8_lossy(other)
        ))),
    }
}

fn read_length_prefixed_string(stream: &mut TcpStream) -> Result<String, AdbError> {
    let mut len_buf = [0u8; 4];
    stream
        .read_exact(&mut len_buf)
        .map_err(|e| AdbError::Protocol(format!("Unexpected EOF reading ADB length prefix: {e}")))?;
    let len_str = std::str::from_utf8(&len_buf).map_err(|_| {
        AdbError::Protocol("Non-UTF8 ADB length prefix".to_owned())
    })?;
    let len = usize::from_str_radix(len_str, 16).map_err(|_| {
        AdbError::Protocol(format!("Invalid hex ADB length prefix '{len_str}'"))
    })?;
    if len == 0 {
        return Ok(String::new());
    }
    if len > MAX_ADB_PAYLOAD_LEN {
        return Err(AdbError::Protocol(format!(
            "ADB payload length {len} exceeds maximum allowed ({MAX_ADB_PAYLOAD_LEN})"
        )));
    }
    let mut data = vec![0u8; len];
    stream
        .read_exact(&mut data)
        .map_err(|e| AdbError::Protocol(format!("Unexpected EOF reading {len} ADB payload bytes: {e}")))?;
    Ok(String::from_utf8_lossy(&data).into_owned())
}

pub fn parse_device_list(raw: &str) -> Vec<AdbDevice> {
    let mut devices = Vec::new();
    for raw_line in raw.lines() {
        let line = raw_line.trim();
        if line.is_empty() {
            continue;
        }
        let mut tokens = line.split_whitespace();
        let Some(serial) = tokens.next() else {
            continue;
        };
        let Some(state) = tokens.next() else {
            continue;
        };

        let mut model = None;
        let mut product = None;
        let mut device = None;
        let mut usb_port = None;
        let mut transport_id = None;

        for token in tokens {
            if let Some((key, value)) = token.split_once(':') {
                if key.is_empty() {
                    continue;
                }
                match key {
                    "model" => model = Some(value.to_owned()),
                    "product" => product = Some(value.to_owned()),
                    "device" => device = Some(value.to_owned()),
                    "usb" => usb_port = Some(value.to_owned()),
                    "transport_id" => transport_id = Some(value.to_owned()),
                    _ => {}
                }
            }
        }

        let transport = if usb_port.is_some() {
            TransportType::Usb
        } else if is_host_port_serial(serial) || serial.contains("_adb-tls-connect") {
            TransportType::Wifi
        } else {
            TransportType::Usb
        };

        devices.push(AdbDevice {
            serial: serial.to_owned(),
            state: state.to_owned(),
            transport,
            model,
            product,
            device,
            usb_port,
            transport_id,
        });
    }
    devices
}

fn is_host_port_serial(serial: &str) -> bool {
    if let Some(rest) = serial.strip_prefix('[') {
        if let Some((ip, port_part)) = rest.split_once("]:") {
            return !ip.is_empty()
                && ip.bytes().all(|b| b.is_ascii_hexdigit() || b == b':')
                && !port_part.is_empty()
                && port_part.bytes().all(|b| b.is_ascii_digit());
        }
        return false;
    }
    if let Some((host, port)) = serial.rsplit_once(':') {
        return !host.is_empty()
            && host
                .bytes()
                .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'.' | b'_' | b'-'))
            && !port.is_empty()
            && port.bytes().all(|b| b.is_ascii_digit());
    }
    false
}

const INSPECT_MARK_PROPS: &str = "__FLASH_PROPS__";
const INSPECT_MARK_WLAN: &str = "__FLASH_WLAN__";
const INSPECT_MARK_PID: &str = "__FLASH_PID__";
const INSPECT_MARK_PS: &str = "__FLASH_PS__";
const INSPECT_MARK_PKG: &str = "__FLASH_PKG__";
const INSPECT_MARK_END: &str = "__FLASH_END__";

fn build_fast_pkg_probe_cmd() -> String {
    let pkg = ROBOT_CONTROLLER_PACKAGE;
    format!(
        "if command -v cmd >/dev/null 2>&1; then \
         cmd package list packages {pkg} 2>/dev/null || pm path {pkg} 2>/dev/null; \
         else pm path {pkg} 2>/dev/null; fi"
    )
}

/// Builds a single POSIX / Android 7.1.2 (API 25 Toybox/Toolbox `sh`) compatible
/// probe script for `inspect_hub`.
///
/// Calls `getprop` once instead of 5 forks, reads `ip -4 addr show wlan0` without
/// `grep|head|cut` pipeline forks, and skips PackageManager lookup completely when
/// `pidof` confirms the Robot Controller is already running (avoiding the ~930 ms
/// ART JVM boot of `pm path` on Android 7.1.2). When stopped, prefers native Binder
/// `cmd package list packages` and falls back to `pm path` only if `cmd` is unavailable.
pub fn build_hub_inspect_script() -> String {
    let pkg = ROBOT_CONTROLLER_PACKAGE;
    let pkg_check = build_fast_pkg_probe_cmd();
    format!(
        "echo {INSPECT_MARK_PROPS}; getprop 2>/dev/null; \
         echo {INSPECT_MARK_WLAN}; ip -4 addr show wlan0 2>/dev/null; \
         if command -v pidof >/dev/null 2>&1; then \
           echo {INSPECT_MARK_PID}; \
           if pidof {pkg} 2>/dev/null; then \
             echo {INSPECT_MARK_PKG}; echo running; \
           else \
             echo {INSPECT_MARK_PKG}; {pkg_check}; \
           fi; \
         else \
           echo {INSPECT_MARK_PS}; ps 2>/dev/null; \
           echo {INSPECT_MARK_PKG}; {pkg_check}; \
         fi; \
         echo {INSPECT_MARK_END}"
    )
}

/// Checks whether `cmd package list packages` or `pm path` output confirms
/// `com.qualcomm.ftcrobotcontroller` is installed.
pub fn is_rc_package_present(output: &str) -> bool {
    let exact_pkg_line = format!("package:{ROBOT_CONTROLLER_PACKAGE}");
    for raw in output.lines() {
        let line = raw.trim();
        if line == exact_pkg_line || line.starts_with("package:/") {
            return true;
        }
    }
    false
}

/// Parses the delimited output of `build_hub_inspect_script()`.
/// Returns `(HubInfo, needs_pm_fallback)` where `needs_pm_fallback` is `true` only
/// when the fast check could not conclusively determine package installation state
/// (for instance if `cmd package` reported an unsupported subcommand).
pub fn parse_hub_inspect_output(device: &AdbDevice, output: &str) -> (HubInfo, bool) {
    #[derive(Clone, Copy, PartialEq, Eq)]
    enum Section {
        None,
        Props,
        Wlan,
        Pid,
        Ps,
        Pkg,
    }

    let mut section = Section::None;
    let mut release = String::new();
    let mut sdk_int = 0;
    let mut abi = String::new();
    let mut tcp_port: Option<u16> = None;
    let mut serv_port: Option<u16> = None;
    let mut wlan_ip: Option<String> = None;
    let mut rc_installed = false;
    let mut rc_pid: Option<u32> = None;
    let mut saw_running_marker = false;
    let mut cmd_unsupported = false;
    let exact_pkg_line = format!("package:{ROBOT_CONTROLLER_PACKAGE}");

    for raw_line in output.lines() {
        let line = raw_line.trim();
        match line {
            INSPECT_MARK_PROPS => {
                section = Section::Props;
                continue;
            }
            INSPECT_MARK_WLAN => {
                section = Section::Wlan;
                continue;
            }
            INSPECT_MARK_PID => {
                section = Section::Pid;
                continue;
            }
            INSPECT_MARK_PS => {
                section = Section::Ps;
                continue;
            }
            INSPECT_MARK_PKG => {
                section = Section::Pkg;
                continue;
            }
            INSPECT_MARK_END => {
                section = Section::None;
                continue;
            }
            _ => {}
        }

        if line.is_empty() {
            continue;
        }

        match section {
            Section::Props => {
                if let Some(rest) = line.strip_prefix('[') {
                    if let Some((key, val_part)) = rest.split_once("]: [") {
                        if let Some(val) = val_part.strip_suffix(']') {
                            let val = val.trim();
                            match key {
                                "ro.build.version.release" => release = val.to_owned(),
                                "ro.build.version.sdk" => sdk_int = val.parse::<i32>().unwrap_or(0),
                                "ro.product.cpu.abi" => abi = val.to_owned(),
                                "persist.adb.tcp.port" => {
                                    tcp_port = val.parse::<u16>().ok().filter(|&p| p > 0);
                                }
                                "service.adb.tcp.port" => {
                                    serv_port = val.parse::<u16>().ok().filter(|&p| p > 0);
                                }
                                _ => {}
                            }
                        }
                    }
                }
            }
            Section::Wlan => {
                if wlan_ip.is_none() {
                    wlan_ip = parse_wlan_ipv4(line);
                }
            }
            Section::Pid => {
                if rc_pid.is_none() {
                    rc_pid = line
                        .split_whitespace()
                        .find_map(|tok| tok.parse::<u32>().ok().filter(|&p| p > 0));
                }
            }
            Section::Ps => {
                if rc_pid.is_none() {
                    rc_pid = parse_ps_pid(line, ROBOT_CONTROLLER_PACKAGE);
                }
            }
            Section::Pkg => {
                if line == "running" {
                    saw_running_marker = true;
                } else if line == exact_pkg_line || line.starts_with("package:/") {
                    rc_installed = true;
                } else {
                    let lower = line.to_ascii_lowercase();
                    if lower.contains("unknown command") || lower.contains("can't find service") {
                        cmd_unsupported = true;
                    }
                }
            }
            Section::None => {}
        }
    }

    if rc_pid.is_some() {
        rc_installed = true;
    }

    let needs_pm_fallback = !rc_installed && (cmd_unsupported || saw_running_marker);

    (
        HubInfo {
            device: device.clone(),
            android_release: release,
            sdk_int,
            cpu_abi: abi,
            wlan_ip,
            adb_tcp_port: serv_port.or(tcp_port),
            robot_controller_installed: rc_installed,
            robot_controller_running: rc_pid.is_some(),
            robot_controller_pid: rc_pid,
        },
        needs_pm_fallback,
    )
}

fn parse_wlan_ipv4(line: &str) -> Option<String> {
    let mut tokens = line.split_whitespace();
    while let Some(tok) = tokens.next() {
        if tok == "inet" {
            if let Some(addr_cidr) = tokens.next() {
                let ip_str = addr_cidr.split('/').next().unwrap_or("");
                if ip_str.parse::<Ipv4Addr>().is_ok() {
                    return Some(ip_str.to_owned());
                }
            }
        }
    }
    None
}

fn parse_ps_pid(line: &str, target_package: &str) -> Option<u32> {
    let mut cols = line.split_whitespace();
    let first = cols.next()?;
    let second = cols.next()?;
    let last = cols.last().unwrap_or(second);
    if last != target_package {
        return None;
    }
    second
        .parse::<u32>()
        .ok()
        .or_else(|| first.parse::<u32>().ok())
        .filter(|&p| p > 0)
}

fn format_devices(devices: &[AdbDevice]) -> String {
    if devices.is_empty() {
        return "<none>".to_owned();
    }
    devices
        .iter()
        .map(|d| format!("{}[{}/{}]", d.serial, d.transport, d.state))
        .collect::<Vec<_>>()
        .join(", ")
}

// ---------------------------------------------------------------------------
// Native HTTP/1.1 client over ADB TCP tunnel
// ---------------------------------------------------------------------------

#[derive(Debug, Clone)]
pub struct HttpResponse {
    pub status_code: u16,
    pub body: String,
    pub connection_close: bool,
}

#[derive(Debug, Clone)]
pub struct FlashHttpClient {
    pub adb: AdbClient,
    pub server_port: u16,
}

impl FlashHttpClient {
    pub fn new(adb: AdbClient, server_port: u16) -> Self {
        Self { adb, server_port }
    }

    pub fn ping(&self, serial: &str) -> Result<bool, AdbError> {
        match self.http_request_once(
            serial,
            "GET",
            "/flash/ping",
            None,
            &[],
            Duration::from_secs(2),
        ) {
            Ok(resp) => Ok(resp.status_code == 200),
            Err(AdbError::ServerUnreachable { .. } | AdbError::DeviceTcpUnreachable { .. }) => {
                Ok(false)
            }
            Err(e) => Err(e),
        }
    }

    pub fn ping_strict(&self, serial: &str) -> Result<String, AdbError> {
        let resp = self.http_request_once(
            serial,
            "GET",
            "/flash/ping",
            None,
            &[],
            Duration::from_secs(2),
        )?;
        if resp.status_code == 200 {
            Ok(resp.body)
        } else {
            Err(AdbError::Protocol(format!(
                "GET /flash/ping returned HTTP {}: {}",
                resp.status_code, resp.body
            )))
        }
    }

    pub fn get_status(&self, serial: &str) -> Result<RuntimeStatus, AdbError> {
        let resp = self.http_request_once(
            serial,
            "GET",
            "/flash/status",
            None,
            &[],
            self.adb.read_timeout,
        )?;
        if !(200..=299).contains(&resp.status_code) {
            return Err(AdbError::Protocol(format!(
                "GET /flash/status returned HTTP {}: {}",
                resp.status_code, resp.body
            )));
        }
        RuntimeStatus::from_json(&resp.body).map_err(AdbError::Protocol)
    }

    pub fn clear(&self, serial: &str) -> Result<DeployResult, AdbError> {
        self.clear_with_options(serial, true)
    }

    pub fn clear_with_options(&self, serial: &str, toast: bool) -> Result<DeployResult, AdbError> {
        let path = if toast {
            "/flash/clear"
        } else {
            "/flash/clear?toast=false"
        };
        let resp = self.http_request_once(
            serial,
            "POST",
            path,
            None,
            &[],
            self.adb.read_timeout,
        )?;
        Ok(DeployResult::from_json(&resp.body).unwrap_or(DeployResult {
            status: DeployStatus::Error,
            message: format!("Clear request failed (HTTP {})", resp.status_code),
            generation_id: None,
            sha256: None,
            reload_time_ms: 0,
            op_modes: vec![],
            active_op_mode: None,
            error_details: Some(resp.body),
            dex_write_ms: 0,
            class_loader_ms: 0,
            scan_ms: 0,
            swap_ms: 0,
            notify_ms: 0,
            delta_depth: 0,
            dashboard_refresh_ms: 0,
            refreshed_dashboards: vec![],
        }))
    }

    pub fn clear_staged(&self, serial: &str) -> Result<(), AdbError> {
        let _ = self.adb.shell(serial, &format!("rm -rf {STAGED_SDCARD_DIR}"))?;
        Ok(())
    }

    pub fn deploy(
        &self,
        serial: &str,
        manifest: &FlashManifest,
        dex_bytes: &[u8],
        force_stop: bool,
        force_reload: bool,
    ) -> Result<DeployResult, AdbError> {
        self.deploy_with_options(serial, manifest, dex_bytes, force_stop, force_reload, true)
    }

    pub fn deploy_with_options(
        &self,
        serial: &str,
        manifest: &FlashManifest,
        dex_bytes: &[u8],
        force_stop: bool,
        force_reload: bool,
        toast: bool,
    ) -> Result<DeployResult, AdbError> {
        let manifest_json = manifest.to_json();
        let manifest_bytes = manifest_json.as_bytes();
        let len_hdr = encode_deploy_frame_header(manifest_bytes.len()).map_err(AdbError::Protocol)?;

        let mut query = Vec::new();
        if force_stop {
            query.push("forceStop=true");
        }
        if force_reload {
            query.push("force=true");
        }
        if !toast {
            query.push("toast=false");
        }
        let path = if query.is_empty() {
            "/flash/deploy".to_owned()
        } else {
            format!("/flash/deploy?{}", query.join("&"))
        };

        let content_length = 4u64 + manifest_bytes.len() as u64 + dex_bytes.len() as u64;
        let stream = self.open_server_stream(serial, self.adb.read_timeout)?;
        let write_stream = stream.try_clone().map_err(|e| {
            AdbError::Io(format!("Failed cloning ADB tunnel stream: {e}"))
        })?;
        let mut writer = BufWriter::with_capacity(64 * 1024, write_stream);
        let headers = format!(
            "POST {path} HTTP/1.1\r\nHost: 127.0.0.1:{}\r\nConnection: close\r\nContent-Type: application/octet-stream\r\nContent-Length: {content_length}\r\n\r\n",
            self.server_port
        );
        let write_res = (|| -> io::Result<()> {
            writer.write_all(headers.as_bytes())?;
            writer.write_all(&len_hdr)?;
            writer.write_all(manifest_bytes)?;
            writer.write_all(dex_bytes)?;
            writer.flush()
        })();
        if let Err(e) = write_res {
            return Err(AdbError::ServerUnreachable {
                serial: serial.to_owned(),
                port: self.server_port,
                detail: format!("write failed: {e}"),
            });
        }
        drop(writer);

        let mut reader = BufReader::with_capacity(16 * 1024, stream);
        let resp = read_http_response(serial, self.server_port, &mut reader)?;
        Ok(DeployResult::from_json(&resp.body).unwrap_or(DeployResult {
            status: DeployStatus::Error,
            message: format!(
                "Invalid JSON response from FlashFTC server (HTTP {})",
                resp.status_code
            ),
            generation_id: None,
            sha256: None,
            reload_time_ms: 0,
            op_modes: vec![],
            active_op_mode: None,
            error_details: Some(resp.body),
            dex_write_ms: 0,
            class_loader_ms: 0,
            scan_ms: 0,
            swap_ms: 0,
            notify_ms: 0,
            delta_depth: 0,
            dashboard_refresh_ms: 0,
            refreshed_dashboards: vec![],
        }))
    }

    pub fn open_keep_alive_tunnel(&self, serial: &str) -> KeepAliveTunnel {
        KeepAliveTunnel {
            client: self.clone(),
            serial: serial.to_owned(),
            reader: None,
        }
    }

    fn open_server_stream(
        &self,
        serial: &str,
        timeout: Duration,
    ) -> Result<TcpStream, AdbError> {
        self.adb
            .open_device_tcp(serial, self.server_port, timeout)
            .map_err(|e| match e {
                AdbError::DeviceTcpUnreachable {
                    serial,
                    port,
                    detail,
                } => AdbError::ServerUnreachable {
                    serial,
                    port,
                    detail,
                },
                other => other,
            })
    }

    fn http_request_once(
        &self,
        serial: &str,
        method: &str,
        path: &str,
        content_type: Option<&str>,
        body: &[u8],
        timeout: Duration,
    ) -> Result<HttpResponse, AdbError> {
        let mut stream = self.open_server_stream(serial, timeout)?;
        let req = build_http_request(method, path, self.server_port, false, content_type, body);
        if let Err(e) = stream.write_all(&req).and_then(|_| stream.flush()) {
            return Err(AdbError::ServerUnreachable {
                serial: serial.to_owned(),
                port: self.server_port,
                detail: format!("connection closed during request write: {e}"),
            });
        }
        let mut reader = BufReader::with_capacity(16 * 1024, stream);
        read_http_response(serial, self.server_port, &mut reader)
    }
}

/// Reusable HTTP/1.1 Keep-Alive connection over a single ADB `tcp:<port>` tunnel.
/// Used by `flash bench` to measure both cold-tunnel and persistent-tunnel latency.
pub struct KeepAliveTunnel {
    client: FlashHttpClient,
    serial: String,
    reader: Option<BufReader<TcpStream>>,
}

impl KeepAliveTunnel {
    pub fn request(
        &mut self,
        method: &str,
        path: &str,
        content_type: Option<&str>,
        body: &[u8],
        timeout: Duration,
    ) -> Result<HttpResponse, AdbError> {
        let had_existing = self.reader.is_some();
        match self.try_request(method, path, content_type, body, timeout) {
            Ok(resp) => Ok(resp),
            Err(AdbError::ServerUnreachable { .. } | AdbError::Io(_)) if had_existing => {
                // Reconnect once if an idle keep-alive socket was closed by the server.
                self.reader = None;
                self.try_request(method, path, content_type, body, timeout)
            }
            Err(e) => Err(e),
        }
    }

    fn try_request(
        &mut self,
        method: &str,
        path: &str,
        content_type: Option<&str>,
        body: &[u8],
        timeout: Duration,
    ) -> Result<HttpResponse, AdbError> {
        let reader = match self.reader.as_mut() {
            Some(r) => r,
            None => {
                let stream = self.client.open_server_stream(&self.serial, timeout)?;
                self.reader
                    .insert(BufReader::with_capacity(16 * 1024, stream))
            }
        };

        let req = build_http_request(
            method,
            path,
            self.client.server_port,
            true,
            content_type,
            body,
        );

        let _ = reader.get_ref().set_read_timeout(Some(timeout));
        let _ = reader.get_ref().set_write_timeout(Some(timeout));

        let write_res = reader
            .get_mut()
            .write_all(&req)
            .and_then(|_| reader.get_mut().flush());
        if let Err(e) = write_res {
            self.reader = None;
            return Err(AdbError::ServerUnreachable {
                serial: self.serial.clone(),
                port: self.client.server_port,
                detail: format!("keep-alive write failed: {e}"),
            });
        }

        match read_http_response(&self.serial, self.client.server_port, reader) {
            Ok(resp) => {
                if resp.connection_close {
                    self.reader = None;
                }
                Ok(resp)
            }
            Err(e) => {
                self.reader = None;
                Err(e)
            }
        }
    }

    pub fn ping_strict(&mut self) -> Result<String, AdbError> {
        let resp = self.request("GET", "/flash/ping", None, &[], Duration::from_secs(2))?;
        if resp.status_code == 200 {
            Ok(resp.body)
        } else {
            Err(AdbError::Protocol(format!(
                "GET /flash/ping returned HTTP {}: {}",
                resp.status_code, resp.body
            )))
        }
    }

    pub fn get_status(&mut self) -> Result<RuntimeStatus, AdbError> {
        let resp = self.request("GET", "/flash/status", None, &[], self.client.adb.read_timeout)?;
        if !(200..=299).contains(&resp.status_code) {
            return Err(AdbError::Protocol(format!(
                "GET /flash/status returned HTTP {}: {}",
                resp.status_code, resp.body
            )));
        }
        RuntimeStatus::from_json(&resp.body).map_err(AdbError::Protocol)
    }
}

fn build_http_request(
    method: &str,
    path: &str,
    server_port: u16,
    keep_alive: bool,
    content_type: Option<&str>,
    body: &[u8],
) -> Vec<u8> {
    let conn = if keep_alive { "keep-alive" } else { "close" };
    let mut header = format!(
        "{method} {path} HTTP/1.1\r\nHost: 127.0.0.1:{server_port}\r\nConnection: {conn}\r\n"
    );
    if !body.is_empty() {
        let ct = content_type.unwrap_or("application/json");
        header.push_str(&format!(
            "Content-Type: {ct}\r\nContent-Length: {}\r\n",
            body.len()
        ));
    } else if method == "POST" {
        header.push_str("Content-Length: 0\r\n");
    }
    header.push_str("\r\n");
    let mut out = header.into_bytes();
    out.extend_from_slice(body);
    out
}

fn read_http_response<R: BufRead>(
    serial: &str,
    server_port: u16,
    reader: &mut R,
) -> Result<HttpResponse, AdbError> {
    let status_line = match read_capped_line(reader, MAX_HTTP_HEADER_LINE) {
        Ok(Some(line)) => line,
        Ok(None) => {
            return Err(AdbError::ServerUnreachable {
                serial: serial.to_owned(),
                port: server_port,
                detail: "empty HTTP response (connection closed)".to_owned(),
            });
        }
        Err(e) => {
            return Err(AdbError::ServerUnreachable {
                serial: serial.to_owned(),
                port: server_port,
                detail: format!("failed reading HTTP status line: {e}"),
            });
        }
    };

    let mut parts = status_line.split_whitespace();
    let http_ver = parts.next().unwrap_or("");
    let status_code = parts
        .next()
        .and_then(|s| s.parse::<u16>().ok())
        .ok_or_else(|| {
            AdbError::Protocol(format!("Malformed HTTP status line: '{status_line}'"))
        })?;

    let mut content_length: Option<usize> = None;
    let mut is_chunked = false;
    let mut connection_close = http_ver.eq_ignore_ascii_case("HTTP/1.0");

    let mut headers_done = false;
    for _ in 0..MAX_HTTP_HEADERS {
        let Some(line) = read_capped_line(reader, MAX_HTTP_HEADER_LINE)
            .map_err(|e| AdbError::Io(format!("Failed reading HTTP headers: {e}")))?
        else {
            headers_done = true;
            break;
        };
        if line.is_empty() {
            headers_done = true;
            break;
        }
        if let Some((k, v)) = line.split_once(':') {
            let key = k.trim().to_ascii_lowercase();
            let val = v.trim();
            match key.as_str() {
                "content-length" => {
                    content_length = val.parse::<usize>().ok();
                }
                "transfer-encoding" => {
                    if val.to_ascii_lowercase().contains("chunked") {
                        is_chunked = true;
                    }
                }
                "connection" => {
                    if val.to_ascii_lowercase().contains("close") {
                        connection_close = true;
                    } else if val.to_ascii_lowercase().contains("keep-alive") {
                        connection_close = false;
                    }
                }
                _ => {}
            }
        }
    }
    if !headers_done {
        return Err(AdbError::Protocol(format!(
            "HTTP response exceeded maximum header count ({MAX_HTTP_HEADERS})"
        )));
    }

    let body_bytes = if is_chunked {
        read_chunked_body(reader)?
    } else if let Some(len) = content_length {
        if len > MAX_HTTP_BODY_LEN {
            return Err(AdbError::Protocol(format!(
                "HTTP Content-Length {len} exceeds maximum ({MAX_HTTP_BODY_LEN})"
            )));
        }
        let mut buf = vec![0u8; len];
        reader
            .read_exact(&mut buf)
            .map_err(|e| AdbError::Io(format!("Truncated HTTP body (expected {len} bytes): {e}")))?;
        buf
    } else {
        connection_close = true;
        let mut buf = Vec::new();
        reader
            .take((MAX_HTTP_BODY_LEN + 1) as u64)
            .read_to_end(&mut buf)
            .map_err(|e| AdbError::Io(format!("Failed reading HTTP body: {e}")))?;
        if buf.len() > MAX_HTTP_BODY_LEN {
            return Err(AdbError::Protocol(format!(
                "HTTP response exceeded maximum body size ({MAX_HTTP_BODY_LEN})"
            )));
        }
        buf
    };

    Ok(HttpResponse {
        status_code,
        body: String::from_utf8_lossy(&body_bytes).into_owned(),
        connection_close,
    })
}

fn read_chunked_body<R: BufRead>(reader: &mut R) -> Result<Vec<u8>, AdbError> {
    let mut out = Vec::new();
    loop {
        let size_line = read_capped_line(reader, MAX_HTTP_HEADER_LINE)
            .map_err(|e| AdbError::Io(format!("Failed reading chunk size: {e}")))?
            .ok_or_else(|| AdbError::Protocol("Unexpected EOF in chunked body".to_owned()))?;
        let hex = size_line.split(';').next().unwrap_or("").trim();
        let chunk_len = usize::from_str_radix(hex, 16)
            .map_err(|_| AdbError::Protocol(format!("Invalid chunk size '{size_line}'")))?;
        if chunk_len == 0 {
            // Drain trailer lines until empty line
            for _ in 0..MAX_HTTP_HEADERS {
                match read_capped_line(reader, MAX_HTTP_HEADER_LINE) {
                    Ok(Some(l)) if l.is_empty() => break,
                    Ok(Some(_)) => continue,
                    _ => break,
                }
            }
            break;
        }
        if out.len().saturating_add(chunk_len) > MAX_HTTP_BODY_LEN {
            return Err(AdbError::Protocol("Chunked HTTP body exceeds limit".to_owned()));
        }
        let start = out.len();
        out.resize(start + chunk_len, 0);
        reader
            .read_exact(&mut out[start..])
            .map_err(|e| AdbError::Io(format!("Truncated chunk data: {e}")))?;
        let _ = read_capped_line(reader, 16);
    }
    Ok(out)
}

fn read_capped_line<R: BufRead>(reader: &mut R, max_len: usize) -> io::Result<Option<String>> {
    let mut buf = Vec::with_capacity(128);
    loop {
        let available = reader.fill_buf()?;
        if available.is_empty() {
            if buf.is_empty() {
                return Ok(None);
            }
            break;
        }
        if let Some(pos) = available.iter().position(|&b| b == b'\n') {
            if buf.len() + pos > max_len {
                return Err(io::Error::new(
                    io::ErrorKind::InvalidData,
                    "HTTP header line exceeded maximum length",
                ));
            }
            buf.extend_from_slice(&available[..pos]);
            reader.consume(pos + 1);
            break;
        } else {
            let n = available.len();
            if buf.len() + n > max_len {
                return Err(io::Error::new(
                    io::ErrorKind::InvalidData,
                    "HTTP header line exceeded maximum length",
                ));
            }
            buf.extend_from_slice(available);
            reader.consume(n);
        }
    }
    if buf.last() == Some(&b'\r') {
        buf.pop();
    }
    Ok(Some(String::from_utf8_lossy(&buf).into_owned()))
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::net::TcpListener;
    use std::sync::atomic::{AtomicUsize, Ordering};

    fn read_mock_adb_cmd(stream: &mut TcpStream) -> String {
        let mut len_buf = [0u8; 4];
        stream.read_exact(&mut len_buf).unwrap();
        let len = usize::from_str_radix(std::str::from_utf8(&len_buf).unwrap(), 16).unwrap();
        let mut cmd = vec![0u8; len];
        stream.read_exact(&mut cmd).unwrap();
        String::from_utf8(cmd).unwrap()
    }

    fn write_mock_okay_str(stream: &mut TcpStream, body: &str) {
        let payload = format!("OKAY{:04x}{body}", body.len());
        stream.write_all(payload.as_bytes()).unwrap();
        stream.flush().unwrap();
    }

    #[test]
    fn encodes_adb_frame_correctly() {
        assert_eq!(encode_adb_request("host:version").unwrap(), b"000chost:version");
        assert_eq!(encode_adb_request("host:devices-l").unwrap(), b"000ehost:devices-l");
        assert_eq!(encode_adb_request("").unwrap(), b"0000");
    }

    #[test]
    fn parses_usb_and_wifi_devices_and_detects_control_hub() {
        let raw = "\
de55d91bca8a7af5       device usb:1-2 product:rk3328_box model:Control_Hub_v1_0 device:rk3328_box transport_id:4\n\
192.168.43.1:5555      device product:ControlHub model:Control_Hub_v1_0 device:rk3328 transport_id:7\n\
10.0.0.42:5555         offline transport_id:8\n\
emulator-5554          device product:sdk_gphone64 model:sdk_gphone64 device:emu64x transport_id:9\n";

        let devices = parse_device_list(raw);
        assert_eq!(devices.len(), 4);

        assert_eq!(devices[0].serial, "de55d91bca8a7af5");
        assert_eq!(devices[0].transport, TransportType::Usb);
        assert!(devices[0].is_online());
        assert!(devices[0].is_control_hub());
        assert_eq!(devices[0].usb_port.as_deref(), Some("1-2"));

        assert_eq!(devices[1].serial, "192.168.43.1:5555");
        assert_eq!(devices[1].transport, TransportType::Wifi);
        assert!(devices[1].is_control_hub());

        assert_eq!(devices[2].serial, "10.0.0.42:5555");
        assert_eq!(devices[2].transport, TransportType::Wifi);
        assert!(!devices[2].is_online());

        assert!(devices[3].is_emulator());
        assert!(!devices[3].is_control_hub());
    }

    #[test]
    fn mock_adb_server_version_devices_shell_and_wifi() {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();

        let server = thread::spawn(move || {
            for _ in 0..5 {
                let (mut stream, _) = listener.accept().unwrap();
                let cmd = read_mock_adb_cmd(&mut stream);
                match cmd.as_str() {
                    "host:version" => write_mock_okay_str(&mut stream, "0029"),
                    "host:devices-l" => write_mock_okay_str(
                        &mut stream,
                        "de55d91bca8a7af5 device usb:1-1 model:Control_Hub_v1_0 transport_id:1\n",
                    ),
                    "host:connect:192.168.43.1:5555" => {
                        write_mock_okay_str(&mut stream, "connected to 192.168.43.1:5555")
                    }
                    "host:disconnect:192.168.43.1:5555" => {
                        write_mock_okay_str(&mut stream, "disconnected 192.168.43.1:5555")
                    }
                    "host:transport:de55d91bca8a7af5" => {
                        stream.write_all(b"OKAY").unwrap();
                        let sub = read_mock_adb_cmd(&mut stream);
                        assert_eq!(sub, "shell:echo hi");
                        stream.write_all(b"OKAYhi\n").unwrap();
                    }
                    other => panic!("unexpected mock adb cmd: {other}"),
                }
            }
        });

        let client = AdbClient::new("127.0.0.1", port);
        assert_eq!(client.server_version().unwrap(), 41);

        let devs = client.list_devices().unwrap();
        assert_eq!(devs.len(), 1);
        assert_eq!(devs[0].serial, "de55d91bca8a7af5");
        assert!(devs[0].is_control_hub());

        assert!(client.connect_wifi("192.168.43.1:5555").unwrap().contains("connected"));
        assert!(client
            .disconnect_wifi(Some("192.168.43.1:5555"))
            .unwrap()
            .contains("disconnected"));
        assert_eq!(client.shell("de55d91bca8a7af5", "echo hi").unwrap(), "hi\n");

        server.join().unwrap();
    }

    #[test]
    fn lazy_server_starter_only_runs_on_connection_refused() {
        // Grab an ephemeral unused port by binding and immediately dropping.
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();
        drop(listener);

        let starts = Arc::new(AtomicUsize::new(0));
        let starts_clone = Arc::clone(&starts);
        let starter: ServerStarter = Arc::new(move |_host, _port, _path| {
            starts_clone.fetch_add(1, Ordering::SeqCst);
            Ok(())
        });

        let client = AdbClient::new("127.0.0.1", port).with_server_starter(starter);
        let err = client.server_version().unwrap_err();
        assert!(matches!(err, AdbError::Connection(_)));
        assert_eq!(starts.load(Ordering::SeqCst), 1);
    }

    #[test]
    fn mock_http_over_adb_tunnel_ping_status_clear_deploy_and_keep_alive() {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();

        let server = thread::spawn(move || {
            // 1. Keep-alive session handling 2 requests on one ADB tunnel!
            {
                let (mut stream, _) = listener.accept().unwrap();
                assert_eq!(read_mock_adb_cmd(&mut stream), "host:transport:hub1");
                stream.write_all(b"OKAY").unwrap();
                assert_eq!(read_mock_adb_cmd(&mut stream), "tcp:18345");
                stream.write_all(b"OKAY").unwrap();

                let mut reader = BufReader::new(stream.try_clone().unwrap());
                // Request 1: GET /flash/ping
                let mut line = String::new();
                reader.read_line(&mut line).unwrap();
                assert!(line.starts_with("GET /flash/ping HTTP/1.1"));
                loop {
                    line.clear();
                    reader.read_line(&mut line).unwrap();
                    if line == "\r\n" || line.is_empty() {
                        break;
                    }
                }
                let pong = r#"{"ok":true}"#;
                let resp1 = format!(
                    "HTTP/1.1 200 OK\r\nConnection: keep-alive\r\nContent-Length: {}\r\n\r\n{pong}",
                    pong.len()
                );
                stream.write_all(resp1.as_bytes()).unwrap();
                stream.flush().unwrap();

                // Request 2 on SAME TCP socket: GET /flash/status
                line.clear();
                reader.read_line(&mut line).unwrap();
                assert!(line.starts_with("GET /flash/status HTTP/1.1"));
                loop {
                    line.clear();
                    reader.read_line(&mut line).unwrap();
                    if line == "\r\n" || line.is_empty() {
                        break;
                    }
                }
                let status = r#"{"runtimeVersion":"0.3.0","hotLoaded":true,"generationId":"gen-7","uptimeMs":42000,"loadedOpModes":[{"name":"Hood Test","group":"Test","flavor":"TELEOP","className":"org.firstinspires.ftc.teamcode.HoodTest"}]}"#;
                let resp2 = format!(
                    "HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Length: {}\r\n\r\n{status}",
                    status.len()
                );
                stream.write_all(resp2.as_bytes()).unwrap();
                stream.flush().unwrap();
            }

            // 2. Binary framed POST /flash/deploy
            {
                let (mut stream, _) = listener.accept().unwrap();
                assert_eq!(read_mock_adb_cmd(&mut stream), "host:transport:hub1");
                stream.write_all(b"OKAY").unwrap();
                assert_eq!(read_mock_adb_cmd(&mut stream), "tcp:18345");
                stream.write_all(b"OKAY").unwrap();

                let mut reader = BufReader::new(stream.try_clone().unwrap());
                let mut line = String::new();
                reader.read_line(&mut line).unwrap();
                assert!(line.starts_with("POST /flash/deploy?forceStop=true HTTP/1.1"));
                let mut content_len = 0usize;
                loop {
                    line.clear();
                    reader.read_line(&mut line).unwrap();
                    if line == "\r\n" || line.is_empty() {
                        break;
                    }
                    if let Some((k, v)) = line.split_once(':') {
                        if k.eq_ignore_ascii_case("content-length") {
                            content_len = v.trim().parse().unwrap();
                        }
                    }
                }
                let mut body = vec![0u8; content_len];
                reader.read_exact(&mut body).unwrap();
                let manifest_len =
                    u32::from_be_bytes([body[0], body[1], body[2], body[3]]) as usize;
                let manifest_str = std::str::from_utf8(&body[4..4 + manifest_len]).unwrap();
                let dex = &body[4 + manifest_len..];
                assert!(manifest_str.contains("\"generationId\":\"gen-delta-1\""));
                assert_eq!(dex, b"dex\n035\0PAYLOAD");

                let deploy_json = r#"{"status":"APPLIED","message":"Delta applied","generationId":"gen-delta-1","reloadTimeMs":19,"dexWriteMs":2,"classLoaderMs":8,"scanMs":7,"swapMs":1,"notifyMs":1}"#;
                let resp = format!(
                    "HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Length: {}\r\n\r\n{deploy_json}",
                    deploy_json.len()
                );
                stream.write_all(resp.as_bytes()).unwrap();
                stream.flush().unwrap();
            }
        });

        let adb = AdbClient::new("127.0.0.1", port);
        let http = FlashHttpClient::new(adb, 18345);

        let mut tunnel = http.open_keep_alive_tunnel("hub1");
        assert!(tunnel.ping_strict().unwrap().contains("true"));
        let st = tunnel.get_status().unwrap();
        assert!(st.hot_loaded);
        assert_eq!(st.generation_id.as_deref(), Some("gen-7"));
        assert_eq!(st.loaded_op_modes.len(), 1);
        assert_eq!(st.loaded_op_modes[0].name, "Hood Test");

        let manifest = FlashManifest {
            protocol_version: 1,
            generation_id: "gen-delta-1".into(),
            sha256: "deadbeef".into(),
            dex_size_bytes: 15,
            class_count: 154,
            build_timestamp_ms: 1234,
            hot_reload_packages: vec!["org.firstinspires.ftc.teamcode".into()],
            pinned_classes: vec![],
            pinned_packages: vec![],
            source_module: ":TeamCode".into(),
            op_mode_classes: vec![],
            registrar_classes: vec![],
            before_reload_classes: vec![],
            after_reload_classes: vec![],
            hardware_classes: vec![],
            pre_indexed: false,
            delta_base_generation_id: Some("gen-0".into()),
            delta_base_sha256: Some("base".into()),
            delta_depth: 1,
            delta_class_count: 1,
            panels_config_classes: vec![],
            pedro_tuner_classes: vec![],
            ftc_dashboard_config_classes: vec![],
        };
        let res = http
            .deploy("hub1", &manifest, b"dex\n035\0PAYLOAD", true, false)
            .unwrap();
        assert_eq!(res.status, DeployStatus::Applied);
        assert_eq!(res.reload_time_ms, 19);

        server.join().unwrap();
    }

    #[test]
    fn handles_malformed_adb_responses_and_device_tcp_refusal_without_panicking() {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();

        let server = thread::spawn(move || {
            // 1. ADB FAIL response
            {
                let (mut stream, _) = listener.accept().unwrap();
                let _ = read_mock_adb_cmd(&mut stream);
                stream.write_all(b"FAIL0010device not found").unwrap();
            }
            // 2. Malformed hex length prefix
            {
                let (mut stream, _) = listener.accept().unwrap();
                let _ = read_mock_adb_cmd(&mut stream);
                stream.write_all(b"OKAYZZZZ").unwrap();
            }
            // 3. Transport OKAY then tcp:18345 FAIL -> ServerUnreachable
            {
                let (mut stream, _) = listener.accept().unwrap();
                let _ = read_mock_adb_cmd(&mut stream);
                stream.write_all(b"OKAY").unwrap();
                let _ = read_mock_adb_cmd(&mut stream);
                stream.write_all(b"FAIL0012connection refused").unwrap();
            }
        });

        let adb = AdbClient::new("127.0.0.1", port);
        let err1 = adb.server_version().unwrap_err();
        assert!(matches!(err1, AdbError::Protocol(ref m) if m.contains("device not found")));

        let err2 = adb.list_devices().unwrap_err();
        assert!(matches!(err2, AdbError::Protocol(_)));

        let http = FlashHttpClient::new(adb, 18345);
        let err3 = http.ping_strict("hub1").unwrap_err();
        assert!(matches!(err3, AdbError::ServerUnreachable { .. }));

        server.join().unwrap();
    }

    #[test]
    fn keep_alive_tunnel_reconnects_transparently_when_server_drops_idle_socket() {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();

        let server = thread::spawn(move || {
            // Connection 1: serves 1 request claiming keep-alive, then immediately closes socket!
            {
                let (mut stream, _) = listener.accept().unwrap();
                assert_eq!(read_mock_adb_cmd(&mut stream), "host:transport:hub1");
                stream.write_all(b"OKAY").unwrap();
                assert_eq!(read_mock_adb_cmd(&mut stream), "tcp:18345");
                stream.write_all(b"OKAY").unwrap();

                let mut reader = BufReader::new(stream.try_clone().unwrap());
                let mut line = String::new();
                loop {
                    line.clear();
                    reader.read_line(&mut line).unwrap();
                    if line == "\r\n" || line.is_empty() {
                        break;
                    }
                }
                let body = r#"{"ok":true,"n":1}"#;
                let resp = format!(
                    "HTTP/1.1 200 OK\r\nConnection: keep-alive\r\nContent-Length: {}\r\n\r\n{body}",
                    body.len()
                );
                stream.write_all(resp.as_bytes()).unwrap();
                stream.flush().unwrap();
                // Drop stream abruptly to simulate idle server eviction
            }

            // Connection 2: client should transparently reconnect and succeed!
            {
                let (mut stream, _) = listener.accept().unwrap();
                assert_eq!(read_mock_adb_cmd(&mut stream), "host:transport:hub1");
                stream.write_all(b"OKAY").unwrap();
                assert_eq!(read_mock_adb_cmd(&mut stream), "tcp:18345");
                stream.write_all(b"OKAY").unwrap();

                let mut reader = BufReader::new(stream.try_clone().unwrap());
                let mut line = String::new();
                loop {
                    line.clear();
                    reader.read_line(&mut line).unwrap();
                    if line == "\r\n" || line.is_empty() {
                        break;
                    }
                }
                let resp = "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nConnection: close\r\n\r\n11\r\n{\"ok\":true,\"n\":2}\r\n0\r\n\r\n";
                stream.write_all(resp.as_bytes()).unwrap();
                stream.flush().unwrap();
            }
        });

        let http = FlashHttpClient::new(AdbClient::new("127.0.0.1", port), 18345);
        let mut tunnel = http.open_keep_alive_tunnel("hub1");
        assert_eq!(tunnel.ping_strict().unwrap(), r#"{"ok":true,"n":1}"#);
        assert_eq!(tunnel.ping_strict().unwrap(), r#"{"ok":true,"n":2}"#);
        server.join().unwrap();
    }

    #[test]
    fn resolves_auto_and_usb_targets_with_control_hub_preference() {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();

        let server = thread::spawn(move || {
            for _ in 0..3 {
                let (mut stream, _) = listener.accept().unwrap();
                assert_eq!(read_mock_adb_cmd(&mut stream), "host:devices-l");
                write_mock_okay_str(
                    &mut stream,
                    "192.168.43.1:5555 device model:Control_Hub_v1_0 transport_id:2\n\
                     de55d91bca8a7af5 device usb:1-3 model:Control_Hub_v1_0 transport_id:3\n",
                );
            }
        });

        let adb = AdbClient::new("127.0.0.1", port);
        let mut cfg = ConnectionConfig {
            adb_port: port,
            ..Default::default()
        };
        assert_eq!(adb.resolve_target(&cfg).unwrap().serial, "de55d91bca8a7af5");

        cfg.prefer_usb = false;
        assert_eq!(adb.resolve_target(&cfg).unwrap().serial, "192.168.43.1:5555");

        cfg.mode = ConnectionMode::Serial;
        cfg.serial = Some("de55d91bca8a7af5".into());
        assert_eq!(adb.resolve_target(&cfg).unwrap().serial, "de55d91bca8a7af5");

        server.join().unwrap();
    }

    #[test]
    fn http_deploy_and_clear_append_toast_false_only_when_disabled() {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();

        let server = thread::spawn(move || {
            let mut request_lines = Vec::new();
            for _ in 0..3 {
                let (mut stream, _) = listener.accept().unwrap();
                assert_eq!(read_mock_adb_cmd(&mut stream), "host:transport:hub1");
                stream.write_all(b"OKAY").unwrap();
                assert_eq!(read_mock_adb_cmd(&mut stream), "tcp:18345");
                stream.write_all(b"OKAY").unwrap();

                let mut reader = BufReader::new(stream.try_clone().unwrap());
                let mut req_line = String::new();
                reader.read_line(&mut req_line).unwrap();
                request_lines.push(req_line.trim().to_owned());

                let mut content_len = 0usize;
                loop {
                    let mut hdr = String::new();
                    reader.read_line(&mut hdr).unwrap();
                    if hdr == "\r\n" || hdr.is_empty() {
                        break;
                    }
                    if let Some((k, v)) = hdr.split_once(':') {
                        if k.trim().eq_ignore_ascii_case("content-length") {
                            content_len = v.trim().parse().unwrap_or(0);
                        }
                    }
                }
                if content_len > 0 {
                    let mut body = vec![0u8; content_len];
                    reader.read_exact(&mut body).unwrap();
                }

                let resp_body = r#"{"status":"APPLIED","message":"ok"}"#;
                let resp = format!(
                    "HTTP/1.1 200 OK\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{resp_body}",
                    resp_body.len()
                );
                stream.write_all(resp.as_bytes()).unwrap();
                stream.flush().unwrap();
            }
            request_lines
        });

        let http = FlashHttpClient::new(AdbClient::new("127.0.0.1", port), 18345);
        let manifest = FlashManifest {
            protocol_version: 1,
            generation_id: "g1".into(),
            sha256: "abc".into(),
            dex_size_bytes: 3,
            class_count: 1,
            build_timestamp_ms: 0,
            hot_reload_packages: vec!["org.firstinspires.ftc.teamcode".into()],
            pinned_classes: vec![],
            pinned_packages: vec![],
            source_module: ":TeamCode".into(),
            op_mode_classes: vec![],
            registrar_classes: vec![],
            before_reload_classes: vec![],
            after_reload_classes: vec![],
            hardware_classes: vec![],
            pre_indexed: true,
            delta_base_generation_id: None,
            delta_base_sha256: None,
            delta_depth: 0,
            delta_class_count: 0,
            panels_config_classes: vec![],
            pedro_tuner_classes: vec![],
            ftc_dashboard_config_classes: vec![],
        };
        http.deploy_with_options("hub1", &manifest, b"dex", true, false, false)
            .unwrap();
        http.deploy_with_options("hub1", &manifest, b"dex", false, false, true)
            .unwrap();
        http.clear_with_options("hub1", false).unwrap();

        let lines = server.join().unwrap();
        assert_eq!(lines[0], "POST /flash/deploy?forceStop=true&toast=false HTTP/1.1");
        assert_eq!(lines[1], "POST /flash/deploy HTTP/1.1");
        assert_eq!(lines[2], "POST /flash/clear?toast=false HTTP/1.1");
    }

    #[test]
    fn formats_device_models_preserving_version_dots_and_word_spaces() {
        assert_eq!(format_device_model("Control_Hub_v1_0"), "Control Hub v1.0");
        assert_eq!(format_device_model("Control_Hub_v2_0"), "Control Hub v2.0");
        assert_eq!(format_device_model("Control_Hub_v2_1"), "Control Hub v2.1");
        assert_eq!(
            format_device_model("Control_Hub_v2_1_3"),
            "Control Hub v2.1.3"
        );
        assert_eq!(format_device_model("Control_Hub_V1_0"), "Control Hub V1.0");
        assert_eq!(format_device_model("Pixel_7_Pro"), "Pixel 7 Pro");
        assert_eq!(format_device_model("SM_G991U"), "SM G991U");
        assert_eq!(format_device_model("Control_Hub_v1.0"), "Control Hub v1.0");
        assert_eq!(format_device_model("Control Hub v1.0"), "Control Hub v1.0");
        assert_eq!(
            format_device_model("Control_Hub_v1.0_2"),
            "Control Hub v1.0.2"
        );
        assert_eq!(
            format_device_model("Control_Hub_v1_0_Beta"),
            "Control Hub v1.0 Beta"
        );
        assert_eq!(format_device_model("v1_0"), "v1.0");
        assert_eq!(format_device_model("moto_g_7"), "moto g 7");
        assert_eq!(format_device_model(""), "");
        assert_eq!(format_device_model("___"), "");

        let hub = AdbDevice {
            serial: "de55d91bca8a7af5".into(),
            state: "device".into(),
            transport: TransportType::Usb,
            model: Some("Control_Hub_v1_0".into()),
            product: Some("ch_v1_box".into()),
            device: Some("rk3328_box".into()),
            usb_port: Some("1-5.3".into()),
            transport_id: Some("1".into()),
        };
        assert_eq!(
            hub.display_name(),
            "USB: de55d91bca8a7af5 (Control Hub v1.0)"
        );
    }

    #[test]
    fn hub_inspect_script_is_posix_safe_and_avoids_bashisms() {
        let script = build_hub_inspect_script();
        assert!(script.contains(INSPECT_MARK_PROPS));
        assert!(script.contains(INSPECT_MARK_WLAN));
        assert!(script.contains(INSPECT_MARK_PID));
        assert!(script.contains(INSPECT_MARK_PS));
        assert!(script.contains(INSPECT_MARK_PKG));
        assert!(script.contains(INSPECT_MARK_END));
        assert!(script.contains(ROBOT_CONTROLLER_PACKAGE));
        assert!(script.contains("ip -4 addr show wlan0"));
        assert!(script.contains("command -v pidof"));
        assert!(script.contains("cmd package list packages"));
        // Verify zero bashisms (must run on Android 7.1.2 API 25 Toybox/mksh `sh`)
        for bashism in ["[[", "((", "<<<", "&>", "local ", "function ", "source "] {
            assert!(
                !script.contains(bashism),
                "batched inspect script must not contain bashism '{bashism}'"
            );
        }
    }

    #[test]
    fn parses_batched_hub_inspect_output_across_running_stopped_ps_and_fallback_cases() {
        let dev = AdbDevice {
            serial: "de55d91bca8a7af5".into(),
            state: "device".into(),
            transport: TransportType::Usb,
            model: Some("Control_Hub_v1_0".into()),
            product: Some("ch_v1_box".into()),
            device: Some("rk3328_box".into()),
            usb_port: Some("1-5.3".into()),
            transport_id: Some("1".into()),
        };

        // 1. Live Android 7.1.2 Control Hub with Robot Controller running (fast path, no pm path)
        let running_out = "\
__FLASH_PROPS__\r\n\
[persist.adb.tcp.port]: [5555]\r\n\
[ro.build.version.release]: [7.1.2]\r\n\
[ro.build.version.sdk]: [25]\r\n\
[ro.product.cpu.abi]: [arm64-v8a]\r\n\
[service.adb.tcp.port]: []\r\n\
__FLASH_WLAN__\r\n\
3: wlan0: <BROADCAST,MULTICAST,UP,LOWER_UP> mtu 1500\r\n\
    inet 192.168.43.1/24 brd 192.168.43.255 scope global wlan0\r\n\
__FLASH_PID__\r\n\
11935\r\n\
__FLASH_PKG__\r\n\
running\r\n\
__FLASH_END__\r\n";
        let (info, fallback) = parse_hub_inspect_output(&dev, running_out);
        assert!(!fallback);
        assert_eq!(info.android_release, "7.1.2");
        assert_eq!(info.sdk_int, 25);
        assert_eq!(info.cpu_abi, "arm64-v8a");
        assert_eq!(info.wlan_ip.as_deref(), Some("192.168.43.1"));
        assert_eq!(info.adb_tcp_port, Some(5555));
        assert!(info.robot_controller_installed);
        assert!(info.robot_controller_running);
        assert_eq!(info.robot_controller_pid, Some(11935));

        // 2. Installed but stopped (`pidof` empty, `cmd package list packages` confirms exact package)
        let stopped_out = "\
__FLASH_PROPS__\n\
[ro.build.version.release]: [7.1.2]\n\
[ro.build.version.sdk]: [25]\n\
[ro.product.cpu.abi]: [arm64-v8a]\n\
[service.adb.tcp.port]: [5555]\n\
__FLASH_WLAN__\n\
__FLASH_PID__\n\
__FLASH_PKG__\n\
package:com.qualcomm.ftcrobotcontroller.helper\n\
package:com.qualcomm.ftcrobotcontroller\n\
__FLASH_END__\n";
        let (info2, fallback2) = parse_hub_inspect_output(&dev, stopped_out);
        assert!(!fallback2);
        assert_eq!(info2.wlan_ip, None);
        assert_eq!(info2.adb_tcp_port, Some(5555));
        assert!(info2.robot_controller_installed);
        assert!(!info2.robot_controller_running);
        assert_eq!(info2.robot_controller_pid, None);

        // 3. Prefix-only package does NOT false-positive as installed
        let prefix_only_out = "\
__FLASH_PROPS__\n\
__FLASH_WLAN__\n\
__FLASH_PID__\n\
__FLASH_PKG__\n\
package:com.qualcomm.ftcrobotcontroller.other\n\
__FLASH_END__\n";
        let (info3, fallback3) = parse_hub_inspect_output(&dev, prefix_only_out);
        assert!(!fallback3);
        assert!(!info3.robot_controller_installed);
        assert!(!info3.robot_controller_running);

        // 4. Legacy `ps` fallback + multiline `pidof` / `pm path` output
        let ps_out = "\
__FLASH_PROPS__\n\
[ro.build.version.release]: [6.0.1]\n\
[ro.build.version.sdk]: [23]\n\
[ro.product.cpu.abi]: [armeabi-v7a]\n\
__FLASH_WLAN__\n\
    inet 10.0.0.12/24 scope global wlan0\n\
__FLASH_PS__\n\
USER      PID   PPID  VSIZE  RSS   WCHAN              PC  NAME\n\
u0_a17    955   147   1545692 39940 SyS_epoll_ 0000000000 S org.firstinspires.ftc.ftcaccesspointservice\n\
u0_a57    4321  147   2530428 188256 futex_wait 0000000000 S com.qualcomm.ftcrobotcontroller\n\
__FLASH_PKG__\n\
package:/data/app/com.qualcomm.ftcrobotcontroller-1/base.apk\n\
__FLASH_END__\n";
        let (info4, fallback4) = parse_hub_inspect_output(&dev, ps_out);
        assert!(!fallback4);
        assert_eq!(info4.android_release, "6.0.1");
        assert_eq!(info4.sdk_int, 23);
        assert_eq!(info4.wlan_ip.as_deref(), Some("10.0.0.12"));
        assert!(info4.robot_controller_installed);
        assert!(info4.robot_controller_running);
        assert_eq!(info4.robot_controller_pid, Some(4321));

        // 5. Multiline pidof output extracts first valid PID
        let multi_pid_out = "\
__FLASH_PID__\n\
  777\n\
  888 999\n\
__FLASH_PKG__\n\
running\n\
__FLASH_END__\n";
        let (info5, fallback5) = parse_hub_inspect_output(&dev, multi_pid_out);
        assert!(!fallback5);
        assert_eq!(info5.robot_controller_pid, Some(777));
        assert!(info5.robot_controller_installed);

        // 6. `cmd` returning "Unknown command" requests `pm path` fallback
        let cmd_err_out = "\
__FLASH_PID__\n\
__FLASH_PKG__\n\
Unknown command: list\n\
__FLASH_END__\n";
        let (info6, fallback6) = parse_hub_inspect_output(&dev, cmd_err_out);
        assert!(fallback6);
        assert!(!info6.robot_controller_installed);

        // 7. `running` marker with empty `pidof` does NOT false-positive; requests fallback
        let empty_running_out = "\
__FLASH_PID__\n\
__FLASH_PKG__\n\
running\n\
__FLASH_END__\n";
        let (info7, fallback7) = parse_hub_inspect_output(&dev, empty_running_out);
        assert!(fallback7);
        assert!(!info7.robot_controller_installed);
    }

    #[test]
    fn inspect_hub_runs_single_batched_shell_call_and_only_falls_back_to_pm_when_needed() {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();

        let server = thread::spawn(move || {
            let mut shell_cmds = Vec::new();
            // Call 1: healthy running hub -> single shell roundtrip!
            {
                let (mut stream, _) = listener.accept().unwrap();
                assert_eq!(read_mock_adb_cmd(&mut stream), "host:transport:hub1");
                stream.write_all(b"OKAY").unwrap();
                let cmd = read_mock_adb_cmd(&mut stream);
                shell_cmds.push(cmd);
                stream
                    .write_all(
                        b"OKAY__FLASH_PROPS__\n[ro.build.version.release]: [7.1.2]\n[ro.build.version.sdk]: [25]\n[ro.product.cpu.abi]: [arm64-v8a]\n__FLASH_WLAN__\n    inet 192.168.43.1/24 scope global wlan0\n__FLASH_PID__\n1234\n__FLASH_PKG__\nrunning\n__FLASH_END__\n",
                    )
                    .unwrap();
            }
            // Call 2: cmd unsupported -> triggers pm path fallback (2 shell calls total)
            {
                let (mut stream, _) = listener.accept().unwrap();
                assert_eq!(read_mock_adb_cmd(&mut stream), "host:transport:hub1");
                stream.write_all(b"OKAY").unwrap();
                let cmd = read_mock_adb_cmd(&mut stream);
                shell_cmds.push(cmd);
                stream
                    .write_all(
                        b"OKAY__FLASH_PROPS__\n[ro.build.version.release]: [7.0]\n__FLASH_PID__\n__FLASH_PKG__\nUnknown command: list\n__FLASH_END__\n",
                    )
                    .unwrap();
            }
            {
                let (mut stream, _) = listener.accept().unwrap();
                assert_eq!(read_mock_adb_cmd(&mut stream), "host:transport:hub1");
                stream.write_all(b"OKAY").unwrap();
                let cmd = read_mock_adb_cmd(&mut stream);
                shell_cmds.push(cmd);
                stream
                    .write_all(b"OKAYpackage:/data/app/com.qualcomm.ftcrobotcontroller-1/base.apk\n")
                    .unwrap();
            }
            shell_cmds
        });

        let dev = AdbDevice {
            serial: "hub1".into(),
            state: "device".into(),
            transport: TransportType::Usb,
            model: Some("Control_Hub_v1_0".into()),
            product: None,
            device: None,
            usb_port: Some("1-1".into()),
            transport_id: Some("1".into()),
        };

        let adb = AdbClient::new("127.0.0.1", port);
        let fast = adb.inspect_hub(&dev).unwrap();
        assert!(fast.robot_controller_installed);
        assert!(fast.robot_controller_running);
        assert_eq!(fast.robot_controller_pid, Some(1234));
        assert_eq!(fast.wlan_ip.as_deref(), Some("192.168.43.1"));

        let fallback = adb.inspect_hub(&dev).unwrap();
        assert!(fallback.robot_controller_installed);
        assert!(!fallback.robot_controller_running);

        let cmds = server.join().unwrap();
        assert_eq!(cmds.len(), 3);
        assert!(cmds[0].starts_with("shell:echo __FLASH_PROPS__"));
        assert!(cmds[1].starts_with("shell:echo __FLASH_PROPS__"));
        assert_eq!(
            cmds[2],
            format!("shell:pm path {ROBOT_CONTROLLER_PACKAGE} 2>/dev/null")
        );
    }
}
