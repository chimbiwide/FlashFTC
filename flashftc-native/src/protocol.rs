//! FlashFTC wire protocol data models, binary framing, and pure-Rust SHA-256.
//!
//! Matches `com.flashftc.protocol.FlashProtocol` byte-for-byte, including v0.3
//! delta-overlay manifest fields and `DELTA_BASE_MISMATCH`.

use crate::json::{parse_json, JsonValue};

pub const PROTOCOL_VERSION: i64 = 1;
pub const DEFAULT_SERVER_PORT: u16 = 18345;
pub const DEFAULT_WIFI_HOST: &str = "192.168.43.1";
pub const DEFAULT_WIFI_ADB_PORT: u16 = 5555;
pub const DEFAULT_ADB_HOST: &str = "127.0.0.1";
pub const DEFAULT_ADB_PORT: u16 = 5037;
pub const ROBOT_CONTROLLER_PACKAGE: &str = "com.qualcomm.ftcrobotcontroller";
pub const ROBOT_CONTROLLER_LAUNCHER_ACTIVITY: &str =
    "org.firstinspires.ftc.robotcontroller.internal.PermissionValidatorWrapper";
pub const ROBOT_CONTROLLER_ACTIVITY: &str =
    "org.firstinspires.ftc.robotcontroller.internal.FtcRobotControllerActivity";
pub const STAGED_SDCARD_DIR: &str = "/sdcard/FIRST/flashftc/staged";
pub const DEFAULT_HOT_RELOAD_PACKAGE: &str = "org.firstinspires.ftc.teamcode";

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum DeployStatus {
    Applied,
    Queued,
    Unchanged,
    Cleared,
    DeltaBaseMismatch,
    Error,
}

impl DeployStatus {
    pub fn from_str_lossy(s: &str) -> Self {
        match s {
            "APPLIED" => DeployStatus::Applied,
            "QUEUED" => DeployStatus::Queued,
            "UNCHANGED" => DeployStatus::Unchanged,
            "CLEARED" => DeployStatus::Cleared,
            "DELTA_BASE_MISMATCH" => DeployStatus::DeltaBaseMismatch,
            _ => DeployStatus::Error,
        }
    }

    pub fn as_str(&self) -> &'static str {
        match self {
            DeployStatus::Applied => "APPLIED",
            DeployStatus::Queued => "QUEUED",
            DeployStatus::Unchanged => "UNCHANGED",
            DeployStatus::Cleared => "CLEARED",
            DeployStatus::DeltaBaseMismatch => "DELTA_BASE_MISMATCH",
            DeployStatus::Error => "ERROR",
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct OpModeInfo {
    pub name: String,
    pub group: String,
    pub flavor: String,
    pub class_name: String,
    pub auto_transition: Option<String>,
}

impl OpModeInfo {
    pub fn from_json_value(v: &JsonValue) -> Option<Self> {
        v.as_object()?;
        Some(Self {
            name: v.get_str("name").unwrap_or("").to_owned(),
            group: v.get_str("group").unwrap_or("").to_owned(),
            flavor: v.get_str("flavor").unwrap_or("").to_owned(),
            class_name: v.get_str("className").unwrap_or("").to_owned(),
            auto_transition: v.get_str("autoTransition").map(ToOwned::to_owned),
        })
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct FlashManifest {
    pub protocol_version: i64,
    pub generation_id: String,
    pub sha256: String,
    pub dex_size_bytes: u64,
    pub class_count: i64,
    pub build_timestamp_ms: i64,
    pub hot_reload_packages: Vec<String>,
    pub pinned_classes: Vec<String>,
    pub pinned_packages: Vec<String>,
    pub source_module: String,
    pub op_mode_classes: Vec<String>,
    pub registrar_classes: Vec<String>,
    pub before_reload_classes: Vec<String>,
    pub after_reload_classes: Vec<String>,
    pub hardware_classes: Vec<String>,
    pub pre_indexed: bool,
    pub delta_base_generation_id: Option<String>,
    pub delta_base_sha256: Option<String>,
    pub delta_depth: i64,
    pub delta_class_count: i64,
    pub panels_config_classes: Vec<String>,
    pub pedro_tuner_classes: Vec<String>,
    pub ftc_dashboard_config_classes: Vec<String>,
}

impl FlashManifest {
    pub fn to_json(&self) -> String {
        JsonValue::object(vec![
            ("protocolVersion", JsonValue::from(self.protocol_version)),
            ("generationId", JsonValue::from(self.generation_id.clone())),
            ("sha256", JsonValue::from(self.sha256.clone())),
            ("dexSizeBytes", JsonValue::from(self.dex_size_bytes)),
            ("classCount", JsonValue::from(self.class_count)),
            ("buildTimestampMs", JsonValue::from(self.build_timestamp_ms)),
            (
                "hotReloadPackages",
                JsonValue::from(self.hot_reload_packages.clone()),
            ),
            ("pinnedClasses", JsonValue::from(self.pinned_classes.clone())),
            (
                "pinnedPackages",
                JsonValue::from(self.pinned_packages.clone()),
            ),
            ("sourceModule", JsonValue::from(self.source_module.clone())),
            (
                "opModeClasses",
                JsonValue::from(self.op_mode_classes.clone()),
            ),
            (
                "registrarClasses",
                JsonValue::from(self.registrar_classes.clone()),
            ),
            (
                "beforeReloadClasses",
                JsonValue::from(self.before_reload_classes.clone()),
            ),
            (
                "afterReloadClasses",
                JsonValue::from(self.after_reload_classes.clone()),
            ),
            (
                "hardwareClasses",
                JsonValue::from(self.hardware_classes.clone()),
            ),
            ("preIndexed", JsonValue::from(self.pre_indexed)),
            (
                "deltaBaseGenerationId",
                JsonValue::from(self.delta_base_generation_id.clone()),
            ),
            (
                "deltaBaseSha256",
                JsonValue::from(self.delta_base_sha256.clone()),
            ),
            ("deltaDepth", JsonValue::from(self.delta_depth)),
            ("deltaClassCount", JsonValue::from(self.delta_class_count)),
            (
                "panelsConfigClasses",
                JsonValue::from(self.panels_config_classes.clone()),
            ),
            (
                "pedroTunerClasses",
                JsonValue::from(self.pedro_tuner_classes.clone()),
            ),
            (
                "ftcDashboardConfigClasses",
                JsonValue::from(self.ftc_dashboard_config_classes.clone()),
            ),
        ])
        .to_json_string()
    }

    pub fn from_json(json: &str) -> Result<Self, String> {
        let v = parse_json(json).map_err(|e| e.to_string())?;
        if v.as_object().is_none() {
            return Err("FlashManifest root must be a JSON object".to_owned());
        }
        Ok(Self {
            protocol_version: v.get_i64("protocolVersion").unwrap_or(PROTOCOL_VERSION),
            generation_id: v.get_str("generationId").unwrap_or("").to_owned(),
            sha256: v.get_str("sha256").unwrap_or("").to_owned(),
            dex_size_bytes: v.get_u64("dexSizeBytes").unwrap_or(0),
            class_count: v.get_i64("classCount").unwrap_or(0),
            build_timestamp_ms: v.get_i64("buildTimestampMs").unwrap_or(0),
            hot_reload_packages: v.get_string_vec("hotReloadPackages"),
            pinned_classes: v.get_string_vec("pinnedClasses"),
            pinned_packages: v.get_string_vec("pinnedPackages"),
            source_module: v.get_str("sourceModule").unwrap_or(":TeamCode").to_owned(),
            op_mode_classes: v.get_string_vec("opModeClasses"),
            registrar_classes: v.get_string_vec("registrarClasses"),
            before_reload_classes: v.get_string_vec("beforeReloadClasses"),
            after_reload_classes: v.get_string_vec("afterReloadClasses"),
            hardware_classes: v.get_string_vec("hardwareClasses"),
            pre_indexed: v.get_bool("preIndexed").unwrap_or(false),
            delta_base_generation_id: v
                .get_str("deltaBaseGenerationId")
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .map(ToOwned::to_owned),
            delta_base_sha256: v
                .get_str("deltaBaseSha256")
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .map(ToOwned::to_owned),
            delta_depth: v.get_i64("deltaDepth").unwrap_or(0),
            delta_class_count: v.get_i64("deltaClassCount").unwrap_or(0),
            panels_config_classes: v.get_string_vec("panelsConfigClasses"),
            pedro_tuner_classes: v.get_string_vec("pedroTunerClasses"),
            ftc_dashboard_config_classes: v.get_string_vec("ftcDashboardConfigClasses"),
        })
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct DeployResult {
    pub status: DeployStatus,
    pub message: String,
    pub generation_id: Option<String>,
    pub sha256: Option<String>,
    pub reload_time_ms: i64,
    pub op_modes: Vec<OpModeInfo>,
    pub active_op_mode: Option<String>,
    pub error_details: Option<String>,
    pub dex_write_ms: i64,
    pub class_loader_ms: i64,
    pub scan_ms: i64,
    pub swap_ms: i64,
    pub notify_ms: i64,
    pub delta_depth: i64,
    pub dashboard_refresh_ms: i64,
    pub refreshed_dashboards: Vec<String>,
}

impl DeployResult {
    pub fn from_json(json: &str) -> Result<Self, String> {
        let v = parse_json(json).map_err(|e| e.to_string())?;
        Self::from_json_value(&v)
    }

    pub fn from_json_value(v: &JsonValue) -> Result<Self, String> {
        if v.as_object().is_none() {
            return Err("DeployResult root must be a JSON object".to_owned());
        }
        let op_modes = v
            .get_array("opModes")
            .map(|items| items.iter().filter_map(OpModeInfo::from_json_value).collect())
            .unwrap_or_default();
        Ok(Self {
            status: DeployStatus::from_str_lossy(v.get_str("status").unwrap_or("ERROR")),
            message: v.get_str("message").unwrap_or("").to_owned(),
            generation_id: v.get_str("generationId").map(ToOwned::to_owned),
            sha256: v.get_str("sha256").map(ToOwned::to_owned),
            reload_time_ms: v.get_i64("reloadTimeMs").unwrap_or(0),
            op_modes,
            active_op_mode: v.get_str("activeOpMode").map(ToOwned::to_owned),
            error_details: v.get_str("errorDetails").map(ToOwned::to_owned),
            dex_write_ms: v.get_i64("dexWriteMs").unwrap_or(0),
            class_loader_ms: v.get_i64("classLoaderMs").unwrap_or(0),
            scan_ms: v.get_i64("scanMs").unwrap_or(0),
            swap_ms: v.get_i64("swapMs").unwrap_or(0),
            notify_ms: v.get_i64("notifyMs").unwrap_or(0),
            delta_depth: v.get_i64("deltaDepth").unwrap_or(0),
            dashboard_refresh_ms: v.get_i64("dashboardRefreshMs").unwrap_or(0),
            refreshed_dashboards: v.get_string_vec("refreshedDashboards"),
        })
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct RuntimeStatus {
    pub protocol_version: i64,
    pub runtime_version: String,
    pub hot_loaded: bool,
    pub generation_id: Option<String>,
    pub sha256: Option<String>,
    pub pending_generation_id: Option<String>,
    pub active_op_mode: Option<String>,
    pub op_mode_running: bool,
    pub event_loop_bound: bool,
    pub uptime_ms: i64,
    pub base_apk_update_time_ms: i64,
    pub base_apk_fingerprint: Option<String>,
    pub loaded_op_modes: Vec<OpModeInfo>,
    pub last_error: Option<String>,
    pub active_warning: Option<String>,
    pub delta_depth: i64,
    pub detected_dashboards: Vec<String>,
}

impl RuntimeStatus {
    pub fn from_json(json: &str) -> Result<Self, String> {
        let v = parse_json(json).map_err(|e| e.to_string())?;
        if v.as_object().is_none() {
            return Err("RuntimeStatus root must be a JSON object".to_owned());
        }
        let loaded_op_modes = v
            .get_array("loadedOpModes")
            .map(|items| items.iter().filter_map(OpModeInfo::from_json_value).collect())
            .unwrap_or_default();
        Ok(Self {
            protocol_version: v.get_i64("protocolVersion").unwrap_or(PROTOCOL_VERSION),
            runtime_version: v.get_str("runtimeVersion").unwrap_or("0.1.0").to_owned(),
            hot_loaded: v.get_bool("hotLoaded").unwrap_or(false),
            generation_id: v.get_str("generationId").map(ToOwned::to_owned),
            sha256: v.get_str("sha256").map(ToOwned::to_owned),
            pending_generation_id: v.get_str("pendingGenerationId").map(ToOwned::to_owned),
            active_op_mode: v.get_str("activeOpMode").map(ToOwned::to_owned),
            op_mode_running: v.get_bool("opModeRunning").unwrap_or(false),
            event_loop_bound: v.get_bool("eventLoopBound").unwrap_or(false),
            uptime_ms: v.get_i64("uptimeMs").unwrap_or(0),
            base_apk_update_time_ms: v.get_i64("baseApkUpdateTimeMs").unwrap_or(0),
            base_apk_fingerprint: v.get_str("baseApkFingerprint").map(ToOwned::to_owned),
            loaded_op_modes,
            last_error: v.get_str("lastError").map(ToOwned::to_owned),
            active_warning: v
                .get_str("activeWarning")
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .map(ToOwned::to_owned),
            delta_depth: v.get_i64("deltaDepth").unwrap_or(0),
            detected_dashboards: v.get_string_vec("detectedDashboards"),
        })
    }
}

/// Binary deploy frame header: 4-byte big-endian manifest length.
pub fn encode_deploy_frame_header(manifest_len: usize) -> Result<[u8; 4], String> {
    let len_u32 =
        u32::try_from(manifest_len).map_err(|_| "manifest JSON exceeds u32::MAX".to_owned())?;
    Ok(len_u32.to_be_bytes())
}

/// Pure-Rust FIPS 180-4 SHA-256 hex digest (zero external crates).
pub fn sha256_hex(data: &[u8]) -> String {
    const K: [u32; 64] = [
        0x428a2f98, 0x71374491, 0xb5c0fbcf, 0xe9b5dba5, 0x3956c25b, 0x59f111f1, 0x923f82a4,
        0xab1c5ed5, 0xd807aa98, 0x12835b01, 0x243185be, 0x550c7dc3, 0x72be5d74, 0x80deb1fe,
        0x9bdc06a7, 0xc19bf174, 0xe49b69c1, 0xefbe4786, 0x0fc19dc6, 0x240ca1cc, 0x2de92c6f,
        0x4a7484aa, 0x5cb0a9dc, 0x76f988da, 0x983e5152, 0xa831c66d, 0xb00327c8, 0xbf597fc7,
        0xc6e00bf3, 0xd5a79147, 0x06ca6351, 0x14292967, 0x27b70a85, 0x2e1b2138, 0x4d2c6dfc,
        0x53380d13, 0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85, 0xa2bfe8a1, 0xa81a664b,
        0xc24b8b70, 0xc76c51a3, 0xd192e819, 0xd6990624, 0xf40e3585, 0x106aa070, 0x19a4c116,
        0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
        0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208, 0x90befffa, 0xa4506ceb, 0xbef9a3f7,
        0xc67178f2,
    ];

    let mut h: [u32; 8] = [
        0x6a09e667, 0xbb67ae85, 0x3c6ef372, 0xa54ff53a, 0x510e527f, 0x9b05688c, 0x1f83d9ab,
        0x5be0cd19,
    ];

    let process_block = |block: &[u8], h: &mut [u32; 8]| {
        let mut w = [0u32; 64];
        for (i, slot) in w.iter_mut().enumerate().take(16) {
            let j = i * 4;
            *slot = u32::from_be_bytes([block[j], block[j + 1], block[j + 2], block[j + 3]]);
        }
        for i in 16..64 {
            let s0 = w[i - 15].rotate_right(7) ^ w[i - 15].rotate_right(18) ^ (w[i - 15] >> 3);
            let s1 = w[i - 2].rotate_right(17) ^ w[i - 2].rotate_right(19) ^ (w[i - 2] >> 10);
            w[i] = w[i - 16]
                .wrapping_add(s0)
                .wrapping_add(w[i - 7])
                .wrapping_add(s1);
        }
        let [mut a, mut b, mut c, mut d, mut e, mut f, mut g, mut hh] = *h;
        for i in 0..64 {
            let s1 = e.rotate_right(6) ^ e.rotate_right(11) ^ e.rotate_right(25);
            let ch = (e & f) ^ ((!e) & g);
            let temp1 = hh
                .wrapping_add(s1)
                .wrapping_add(ch)
                .wrapping_add(K[i])
                .wrapping_add(w[i]);
            let s0 = a.rotate_right(2) ^ a.rotate_right(13) ^ a.rotate_right(22);
            let maj = (a & b) ^ (a & c) ^ (b & c);
            let temp2 = s0.wrapping_add(maj);

            hh = g;
            g = f;
            f = e;
            e = d.wrapping_add(temp1);
            d = c;
            c = b;
            b = a;
            a = temp1.wrapping_add(temp2);
        }
        h[0] = h[0].wrapping_add(a);
        h[1] = h[1].wrapping_add(b);
        h[2] = h[2].wrapping_add(c);
        h[3] = h[3].wrapping_add(d);
        h[4] = h[4].wrapping_add(e);
        h[5] = h[5].wrapping_add(f);
        h[6] = h[6].wrapping_add(g);
        h[7] = h[7].wrapping_add(hh);
    };

    let (chunks, rem) = data.as_chunks::<64>();
    for chunk in chunks {
        process_block(chunk, &mut h);
    }

    let mut tail = [0u8; 128];
    tail[..rem.len()].copy_from_slice(rem);
    tail[rem.len()] = 0x80;
    let bit_len = (data.len() as u64).wrapping_mul(8);
    if rem.len() < 56 {
        tail[56..64].copy_from_slice(&bit_len.to_be_bytes());
        process_block(&tail[..64], &mut h);
    } else {
        tail[120..128].copy_from_slice(&bit_len.to_be_bytes());
        process_block(&tail[..64], &mut h);
        process_block(&tail[64..128], &mut h);
    }

    const HEX: &[u8; 16] = b"0123456789abcdef";
    let mut out = String::with_capacity(64);
    for word in h {
        for byte in word.to_be_bytes() {
            out.push(HEX[(byte >> 4) as usize] as char);
            out.push(HEX[(byte & 0x0f) as usize] as char);
        }
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn sha256_matches_nist_vectors() {
        assert_eq!(
            sha256_hex(b""),
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
        );
        assert_eq!(
            sha256_hex(b"abc"),
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        );
        assert_eq!(
            sha256_hex(b"abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq"),
            "248d6a61d20638b8e5c026930c3e6039a33ce45964ff2167f6ecedd419db06c1"
        );
    }

    #[test]
    fn manifest_delta_fields_roundtrip() {
        let m = FlashManifest {
            protocol_version: PROTOCOL_VERSION,
            generation_id: "gen-2".into(),
            sha256: "abc123".into(),
            dex_size_bytes: 6554,
            class_count: 154,
            build_timestamp_ms: 1700000000000,
            hot_reload_packages: vec!["org.firstinspires.ftc.teamcode".into()],
            pinned_classes: vec![],
            pinned_packages: vec![],
            source_module: ":TeamCode".into(),
            op_mode_classes: vec!["org.firstinspires.ftc.teamcode.HoodTest".into()],
            registrar_classes: vec![],
            before_reload_classes: vec![],
            after_reload_classes: vec![],
            hardware_classes: vec![],
            pre_indexed: true,
            delta_base_generation_id: Some("gen-1".into()),
            delta_base_sha256: Some("base999".into()),
            delta_depth: 1,
            delta_class_count: 2,
            panels_config_classes: vec!["org.firstinspires.ftc.teamcode.RobotConfig".into()],
            pedro_tuner_classes: vec!["org.firstinspires.ftc.teamcode.pedro.Tuning".into()],
            ftc_dashboard_config_classes: vec!["org.firstinspires.ftc.teamcode.DriveConstants".into()],
        };
        let encoded = m.to_json();
        let decoded = FlashManifest::from_json(&encoded).unwrap();
        assert_eq!(decoded, m);
    }

    #[test]
    fn deploy_result_parses_delta_base_mismatch() {
        let raw = r#"{"status":"DELTA_BASE_MISMATCH","message":"Base mismatch","reloadTimeMs":0,"dexWriteMs":0}"#;
        let parsed = DeployResult::from_json(raw).unwrap();
        assert_eq!(parsed.status, DeployStatus::DeltaBaseMismatch);
        assert_eq!(parsed.message, "Base mismatch");
        assert_eq!(parsed.dashboard_refresh_ms, 0);
        assert!(parsed.refreshed_dashboards.is_empty());
    }

    #[test]
    fn deploy_result_and_runtime_status_parse_dashboard_telemetry() {
        let deploy_json = r#"{"status":"APPLIED","message":"ok","reloadTimeMs":22,"dashboardRefreshMs":4,"refreshedDashboards":["Panels(3)","Pedro(4)","FtcDashboard(2)"]}"#;
        let dr = DeployResult::from_json(deploy_json).unwrap();
        assert_eq!(dr.dashboard_refresh_ms, 4);
        assert_eq!(
            dr.refreshed_dashboards,
            vec!["Panels(3)", "Pedro(4)", "FtcDashboard(2)"]
        );

        let status_json = r#"{"hotLoaded":true,"runtimeVersion":"0.4.0","detectedDashboards":["Panels","Pedro","FtcDashboard"]}"#;
        let st = RuntimeStatus::from_json(status_json).unwrap();
        assert_eq!(
            st.detected_dashboards,
            vec!["Panels", "Pedro", "FtcDashboard"]
        );

        // Backward compatibility when dashboard fields are omitted
        let legacy_status = RuntimeStatus::from_json(r#"{"hotLoaded":false}"#).unwrap();
        assert!(legacy_status.detected_dashboards.is_empty());
        assert_eq!(legacy_status.active_warning, None);
    }

    #[test]
    fn runtime_status_parses_active_warning_and_handles_null_blank_or_absent() {
        let active_json = r#"{"hotLoaded":false,"runtimeVersion":"0.1.0","activeWarning":"FlashFTC hot-load error: Unsupported Content-Encoding: br"}"#;
        let st = RuntimeStatus::from_json(active_json).unwrap();
        assert_eq!(
            st.active_warning.as_deref(),
            Some("FlashFTC hot-load error: Unsupported Content-Encoding: br")
        );

        let null_json = r#"{"hotLoaded":false,"activeWarning":null}"#;
        assert_eq!(
            RuntimeStatus::from_json(null_json).unwrap().active_warning,
            None
        );

        let blank_json = r#"{"hotLoaded":false,"activeWarning":"   "}"#;
        assert_eq!(
            RuntimeStatus::from_json(blank_json).unwrap().active_warning,
            None
        );

        let omitted_json = r#"{"hotLoaded":true,"runtimeVersion":"0.1.0"}"#;
        assert_eq!(
            RuntimeStatus::from_json(omitted_json)
                .unwrap()
                .active_warning,
            None
        );
    }
}
