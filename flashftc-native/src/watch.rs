//! Native low-overhead recursive source file watcher over `TeamCode/src`
//! (and any additional source roots listed in `project-spec.json`).
//!
//! Uses pure `std::fs` metadata polling (`len` + nanosecond `mtime`) with
//! configurable poll interval (default 50 ms) and debounce window (default 30 ms),
//! adding zero crate dependencies and <1 ms scan cost on typical FTC repos.

use std::collections::BTreeMap;
use std::fs;
use std::path::{Path, PathBuf};
use std::thread;
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use crate::daemon::{
    ensure_project_spec, format_dashboard_telemetry, format_deploy_summary_styled,
    format_warnings_block, DaemonClient, DaemonDeployRequest, DaemonError, FtcProject,
};
use crate::json::parse_json;
use crate::term::Style;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct FileStamp {
    pub len: u64,
    pub mtime_nanos: u128,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SourceChangeSet {
    pub changed: Vec<PathBuf>,
    pub removed: Vec<PathBuf>,
}

impl SourceChangeSet {
    pub fn is_empty(&self) -> bool {
        self.changed.is_empty() && self.removed.is_empty()
    }

    pub fn summary(&self, base_dir: &Path) -> String {
        let mut names = Vec::new();
        for p in &self.changed {
            let rel = p.strip_prefix(base_dir).unwrap_or(p);
            names.push(rel.display().to_string());
        }
        for p in &self.removed {
            let rel = p.strip_prefix(base_dir).unwrap_or(p);
            names.push(format!("{} (deleted)", rel.display()));
        }
        if names.len() <= 3 {
            names.join(", ")
        } else {
            format!(
                "{}, {} (+{} more)",
                names[0],
                names[1],
                names.len() - 2
            )
        }
    }
}

pub fn is_watched_source_file(path: &Path) -> bool {
    matches!(
        path.extension().and_then(|e| e.to_str()),
        Some("kt" | "kts" | "java")
    )
}

/// Resolves source directories to watch: reads `kotlinSourceDirs` + `javaSourceDirs` from
/// `project-spec.json` if available, falling back to `<module_dir>/src`.
pub fn resolve_watch_roots(project: &FtcProject, spec_path: &Path) -> Vec<PathBuf> {
    let mut roots = Vec::new();
    if let Ok(raw) = fs::read_to_string(spec_path) {
        if let Ok(val) = parse_json(&raw) {
            for key in ["kotlinSourceDirs", "javaSourceDirs"] {
                for dir in val.get_string_vec(key) {
                    let pb = PathBuf::from(dir);
                    if pb.is_dir() && !roots.contains(&pb) {
                        roots.push(pb);
                    }
                }
            }
        }
    }
    if roots.is_empty() {
        let default_src = project.module_dir.join("src");
        if default_src.is_dir() {
            roots.push(default_src);
        } else {
            roots.push(project.module_dir.clone());
        }
    }
    roots
}

pub fn snapshot_sources(roots: &[PathBuf]) -> BTreeMap<PathBuf, FileStamp> {
    let mut map = BTreeMap::new();
    for root in roots {
        scan_dir_recursive(root, &mut map);
    }
    map
}

fn scan_dir_recursive(dir: &Path, out: &mut BTreeMap<PathBuf, FileStamp>) {
    let Ok(entries) = fs::read_dir(dir) else {
        return;
    };
    for entry in entries.flatten() {
        let path = entry.path();
        let file_name = entry.file_name();
        let name = file_name.to_string_lossy();
        if name.starts_with('.') || name == "build" {
            continue;
        }
        let Ok(file_type) = entry.file_type() else {
            continue;
        };
        if file_type.is_dir() {
            scan_dir_recursive(&path, out);
        } else if file_type.is_file() && is_watched_source_file(&path) {
            if let Ok(meta) = entry.metadata() {
                let mtime_nanos = meta
                    .modified()
                    .ok()
                    .and_then(|t| t.duration_since(UNIX_EPOCH).ok())
                    .map(|d| d.as_nanos())
                    .unwrap_or(0);
                out.insert(
                    path,
                    FileStamp {
                        len: meta.len(),
                        mtime_nanos,
                    },
                );
            }
        }
    }
}

pub fn diff_snapshots(
    prev: &BTreeMap<PathBuf, FileStamp>,
    curr: &BTreeMap<PathBuf, FileStamp>,
) -> SourceChangeSet {
    let mut changed = Vec::new();
    let mut removed = Vec::new();
    for (path, stamp) in curr {
        match prev.get(path) {
            Some(old) if old == stamp => {}
            _ => changed.push(path.clone()),
        }
    }
    for path in prev.keys() {
        if !curr.contains_key(path) {
            removed.push(path.clone());
        }
    }
    SourceChangeSet { changed, removed }
}

pub struct WatchOptions {
    pub interval: Duration,
    pub debounce: Duration,
    pub no_initial: bool,
    pub verbose: bool,
}

pub fn run_watch_loop(
    daemon: &DaemonClient,
    project: &FtcProject,
    base_req: &DaemonDeployRequest,
    opts: &WatchOptions,
) -> Result<(), DaemonError> {
    let spec_path = ensure_project_spec(project, opts.verbose)?;
    let _pong = daemon.ensure_running()?;

    let mut req = base_req.clone();
    req.project_dir = project.module_dir.display().to_string();
    req.spec_path = spec_path.display().to_string();

    let watch_roots = resolve_watch_roots(project, &spec_path);
    let mut last_snapshot = snapshot_sources(&watch_roots);

    println!(
        "FlashFTC Watch active ({} source files across {} root{}, poll={}ms, debounce={}ms, Ctrl+C to stop)",
        last_snapshot.len(),
        watch_roots.len(),
        if watch_roots.len() == 1 { "" } else { "s" },
        opts.interval.as_millis(),
        opts.debounce.as_millis(),
    );
    for r in &watch_roots {
        println!("   Watching: {}", r.display());
    }

    if !opts.no_initial {
        trigger_deploy(daemon, &req, &project.module_path, "initial", opts.verbose);
    }

    let poll_sleep = opts.interval.max(Duration::from_millis(10));
    let debounce = opts.debounce.max(Duration::from_millis(10));

    loop {
        thread::sleep(poll_sleep);
        let current = snapshot_sources(&watch_roots);
        let mut pending = diff_snapshots(&last_snapshot, &current);
        if pending.is_empty() {
            continue;
        }
        last_snapshot = current;

        // Debounce burst saves (e.g., IDE save-all / atomic rename flush)
        let mut last_event = Instant::now();
        while last_event.elapsed() < debounce {
            let remaining = debounce.saturating_sub(last_event.elapsed());
            thread::sleep(remaining.min(Duration::from_millis(15)));
            let next = snapshot_sources(&watch_roots);
            let extra = diff_snapshots(&last_snapshot, &next);
            if !extra.is_empty() {
                for p in extra.changed {
                    if !pending.changed.contains(&p) {
                        pending.changed.push(p);
                    }
                }
                for p in extra.removed {
                    if !pending.removed.contains(&p) {
                        pending.removed.push(p);
                    }
                }
                last_snapshot = next;
                last_event = Instant::now();
            }
        }

        let summary = pending.summary(&project.module_dir);
        trigger_deploy(daemon, &req, &project.module_path, &summary, opts.verbose);
    }
}

fn trigger_deploy(
    daemon: &DaemonClient,
    req: &DaemonDeployRequest,
    module_path: &str,
    reason: &str,
    verbose: bool,
) {
    let t0 = Instant::now();
    let style = Style::detect_stdout();
    let err_style = Style::detect_stderr();
    // Auto-revive daemon if it idled out during a long coding session
    if daemon.ping().is_err() {
        if let Err(e) = daemon.ensure_running() {
            eprintln!("[watch] {} {e}", err_style.red("flashd unavailable:"));
            return;
        }
    }
    match daemon.deploy(req) {
        Ok(resp) => {
            let wall_ms = t0.elapsed().as_millis() as u64;
            if resp.ok {
                println!(
                    "[{}] {}",
                    style.dim(reason),
                    format_deploy_summary_styled(&resp, wall_ms, style)
                );
                if let Some(warn_block) = format_warnings_block(&resp.warnings, module_path, style) {
                    println!("{warn_block}");
                }
                if verbose {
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
                                "hub detail: write={}ms cl={}ms scan={}ms swap={}ms notify={}ms{dash_extra} (depth={})",
                                dr.dex_write_ms,
                                dr.class_loader_ms,
                                dr.scan_ms,
                                dr.swap_ms,
                                dr.notify_ms,
                                dr.delta_depth,
                            ))
                        );
                    }
                }
            } else {
                let err_msg = resp
                    .error
                    .as_deref()
                    .filter(|s| !s.is_empty())
                    .unwrap_or(&resp.message);
                eprintln!(
                    "[{reason}] {} {err_msg}",
                    err_style.bold_red("ERROR: FlashFTC deploy failed:")
                );
                if let Some(details) = &resp.error_details {
                    if !details.trim().is_empty() {
                        eprintln!("{details}");
                    }
                }
            }
        }
        Err(e) => {
            eprintln!(
                "[{reason}] {} {e}",
                err_style.bold_red("ERROR: flashd IPC error:")
            );
        }
    }
}

/// Helper for unit tests / formatting.
pub fn unix_epoch_ms() -> u128 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis())
        .unwrap_or(0)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::env;

    #[test]
    fn detects_added_modified_and_deleted_sources() {
        let tmp = env::temp_dir().join(format!("flashftc_watch_test_{}", std::process::id()));
        let _ = fs::remove_dir_all(&tmp);
        let src = tmp.join("src").join("main").join("java");
        fs::create_dir_all(&src).unwrap();

        let kt = src.join("Op.kt");
        let txt = src.join("notes.txt");
        fs::write(&kt, "class Op {}").unwrap();
        fs::write(&txt, "ignored").unwrap();

        let snap1 = snapshot_sources(&[tmp.join("src")]);
        assert_eq!(snap1.len(), 1);
        assert!(snap1.contains_key(&kt));

        let java = src.join("Helper.java");
        fs::write(&java, "class Helper {}").unwrap();
        fs::write(&kt, "class Op { val x = 1 }").unwrap();

        let snap2 = snapshot_sources(&[tmp.join("src")]);
        let diff1 = diff_snapshots(&snap1, &snap2);
        assert_eq!(diff1.changed.len(), 2);
        assert!(diff1.removed.is_empty());

        fs::remove_file(&java).unwrap();
        let snap3 = snapshot_sources(&[tmp.join("src")]);
        let diff2 = diff_snapshots(&snap2, &snap3);
        assert!(diff2.changed.is_empty());
        assert_eq!(diff2.removed, vec![java]);

        let _ = fs::remove_dir_all(&tmp);
    }
}
