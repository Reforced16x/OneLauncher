use std::collections::{BTreeSet, HashSet};
use std::fs;
use std::io;
use std::path::{Path, PathBuf};
use std::time::{SystemTime, UNIX_EPOCH};

use directories::BaseDirs;
use serde::{Deserialize, Serialize};

/// Recording file staged inside `<game_dir>/config/` when replaying a recorded benchmark scenario.
pub const BENCHMARK_RECORDING_FILE: &str = "oneclient_diag_recording.json";

/// Staging file written inside `<game_dir>/` by `BenchRuntime` when a user runs `/diag save` or
/// exits a singleplayer world while recording.
pub const BENCHMARK_RECORDING_STAGING_FILE: &str = "oneclient_diag_recording_staging.json";

pub const SCENARIO_MANIFEST_FILE: &str = "manifest.json";
pub const SCENARIO_RECORDING_FILE: &str = "recording.json";
pub const SCENARIO_WORLD_DIR_NAME: &str = "world";

/// Bitflags stored in [`DiagnosticRecordingTick::flags`].
pub const TICK_FLAG_SPRINT: u8 = 1 << 0;
pub const TICK_FLAG_SNEAK: u8 = 1 << 1;
pub const TICK_FLAG_SWING: u8 = 1 << 2;
pub const TICK_FLAG_HUD_HIDDEN: u8 = 1 << 3;
pub const TICK_FLAG_SCREEN_OPEN: u8 = 1 << 4;

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct DiagnosticRecordingTick {
    /// Zero-based client tick index (20 TPS).
    #[serde(rename = "t")]
    pub tick: u32,
    pub x: f64,
    pub y: f64,
    pub z: f64,
    pub yaw: f32,
    pub pitch: f32,
    /// Camera perspective: `0` = First Person, `1` = Third Person Back (F5), `2` = Third Person Front.
    #[serde(rename = "p", default)]
    pub perspective: u8,
    /// Bitmask of [`TICK_FLAG_SPRINT`], [`TICK_FLAG_SNEAK`], [`TICK_FLAG_SWING`], [`TICK_FLAG_HUD_HIDDEN`], [`TICK_FLAG_SCREEN_OPEN`].
    #[serde(rename = "f", default)]
    pub flags: u8,
    /// Active hotbar slot (`0..=8`).
    #[serde(rename = "h", default)]
    pub hotbar: u8,
    /// Active `KeyMapping` IDs held or clicked on this tick (e.g. `key.attack`, `key.use`, `key.zoomify.zoom`).
    #[serde(rename = "k", default, skip_serializing_if = "Vec::is_empty")]
    pub keys: Vec<String>,
    /// Hotbar slot item updates made via GUI (Creative Inventory / chests), encoded as `"<slot>=<item_id>"`.
    #[serde(rename = "s", default, skip_serializing_if = "Vec::is_empty")]
    pub slot_items: Vec<String>,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct DiagnosticRecording {
    #[serde(default = "default_recording_version")]
    pub version: u32,
    #[serde(default)]
    pub name: String,
    #[serde(default)]
    pub world_folder: String,
    #[serde(default)]
    pub mc_version: String,
    /// Relative folder inside `<game_dir>/` holding the world snapshot taken at `/diag rec`.
    /// Consumed and cleared during `import_staged_recording`.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub initial_world_dir: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub start_day_time: Option<i64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub start_weather: Option<String>,
    /// Chunks `[cx, cz]` where `attack`/`use` occurred during recording (cleared during import).
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub modified_chunks: Vec<[i32; 2]>,
    /// Brand-new chunks `[cx, cz]` that were also modified during recording; force-generated
    /// cleanly from the seed during warmup so replay starts with untouched terrain.
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub pregen_chunks: Vec<[i32; 2]>,
    #[serde(default)]
    pub ticks: Vec<DiagnosticRecordingTick>,
}

const fn default_recording_version() -> u32 {
    1
}

impl DiagnosticRecording {
    /// Returns the estimated duration in whole seconds (rounded up, minimum 1s when non-empty).
    #[must_use]
    pub fn duration_secs(&self) -> u32 {
        if self.ticks.is_empty() {
            return 0;
        }
        let secs = self.ticks.len().div_ceil(20);
        u32::try_from(secs).unwrap_or(u32::MAX).max(1)
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct DiagnosticScenarioManifest {
    pub id: String,
    pub name: String,
    pub mc_version: String,
    pub duration_secs: u32,
    pub tick_count: usize,
    pub created_at_unix: u64,
    #[serde(default)]
    pub is_preset: bool,
    #[serde(default)]
    pub description: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct DiagnosticScenario {
    pub id: String,
    pub name: String,
    pub mc_version: String,
    pub duration_secs: u32,
    pub tick_count: usize,
    pub created_at_unix: u64,
    pub is_preset: bool,
    pub description: String,
    pub scenario_dir: PathBuf,
    pub world_dir: PathBuf,
    pub recording_path: PathBuf,
}

impl DiagnosticScenario {
    #[must_use]
    pub fn display_label(&self) -> String {
        let prefix = if self.is_preset { "[Preset] " } else { "" };
        if self.mc_version.trim().is_empty() {
            format!("{prefix}{} ({}s)", self.name, self.duration_secs)
        } else {
            format!(
                "{prefix}{} ({}s · MC {})",
                self.name, self.duration_secs, self.mc_version
            )
        }
    }
}

/// Directory storing user-recorded diagnostic scenarios (`<data_dir>/OneClient/diagnostics/scenarios`).
#[must_use]
pub fn scenarios_root_dir() -> Option<PathBuf> {
    BaseDirs::new().map(|b| {
        b.data_dir()
            .join("OneClient")
            .join("diagnostics")
            .join("scenarios")
    })
}

/// Directory storing curated preset diagnostic scenarios (`<data_dir>/OneClient/diagnostics/presets`).
#[must_use]
pub fn presets_root_dir() -> Option<PathBuf> {
    BaseDirs::new().map(|b| {
        b.data_dir()
            .join("OneClient")
            .join("diagnostics")
            .join("presets")
    })
}

/// Discovers all valid preset and user-recorded diagnostic scenarios on disk.
///
/// Presets are listed first (sorted by name), followed by user recordings (newest first).
#[must_use]
pub fn discover_diagnostic_scenarios() -> Vec<DiagnosticScenario> {
    let presets = presets_root_dir();
    let scenarios = scenarios_root_dir();
    discover_diagnostic_scenarios_in(presets.as_deref(), scenarios.as_deref())
}

#[must_use]
pub fn discover_diagnostic_scenarios_in(
    presets_dir: Option<&Path>,
    scenarios_dir: Option<&Path>,
) -> Vec<DiagnosticScenario> {
    let mut preset_list = Vec::new();
    if let Some(dir) = presets_dir {
        collect_scenarios_from_dir(dir, true, &mut preset_list);
    }
    preset_list.sort_by_key(|a| a.name.to_lowercase());

    let mut user_list = Vec::new();
    if let Some(dir) = scenarios_dir {
        collect_scenarios_from_dir(dir, false, &mut user_list);
    }
    user_list.sort_by(|a, b| {
        b.created_at_unix
            .cmp(&a.created_at_unix)
            .then_with(|| a.name.to_lowercase().cmp(&b.name.to_lowercase()))
    });

    preset_list.extend(user_list);
    preset_list
}

fn collect_scenarios_from_dir(dir: &Path, force_preset: bool, out: &mut Vec<DiagnosticScenario>) {
    let Ok(entries) = fs::read_dir(dir) else {
        return;
    };
    for entry in entries.flatten() {
        let path = entry.path();
        if !path.is_dir() {
            continue;
        }
        if let Some(mut scenario) = load_scenario_dir(&path) {
            if force_preset {
                scenario.is_preset = true;
            }
            out.push(scenario);
        }
    }
}

fn load_scenario_dir(scenario_dir: &Path) -> Option<DiagnosticScenario> {
    let world_dir = scenario_dir.join(SCENARIO_WORLD_DIR_NAME);
    let recording_path = scenario_dir.join(SCENARIO_RECORDING_FILE);
    if !world_dir.join("level.dat").is_file() || !recording_path.is_file() {
        return None;
    }

    let manifest_path = scenario_dir.join(SCENARIO_MANIFEST_FILE);
    if let Ok(bytes) = fs::read(&manifest_path)
        && let Ok(manifest) = serde_json::from_slice::<DiagnosticScenarioManifest>(&bytes)
    {
        return Some(DiagnosticScenario {
            id: manifest.id,
            name: manifest.name,
            mc_version: manifest.mc_version,
            duration_secs: manifest.duration_secs.max(1),
            tick_count: manifest.tick_count,
            created_at_unix: manifest.created_at_unix,
            is_preset: manifest.is_preset,
            description: manifest.description,
            scenario_dir: scenario_dir.to_path_buf(),
            world_dir,
            recording_path,
        });
    }

    // Fallback: synthesize metadata directly from `recording.json` if `manifest.json` was omitted
    let rec_bytes = fs::read(&recording_path).ok()?;
    let rec = serde_json::from_slice::<DiagnosticRecording>(&rec_bytes).ok()?;
    if rec.ticks.is_empty() {
        return None;
    }
    let dir_name = scenario_dir
        .file_name()
        .map(|s| s.to_string_lossy().to_string())
        .unwrap_or_else(|| "scenario".to_string());
    let name = if rec.name.trim().is_empty() {
        dir_name.clone()
    } else {
        rec.name.trim().to_string()
    };
    let duration_secs = rec.duration_secs();
    Some(DiagnosticScenario {
        id: dir_name,
        name,
        mc_version: rec.mc_version,
        duration_secs,
        tick_count: rec.ticks.len(),
        created_at_unix: 0,
        is_preset: false,
        description: String::new(),
        scenario_dir: scenario_dir.to_path_buf(),
        world_dir,
        recording_path,
    })
}

/// Imports a staged recording written by `BenchRuntime` (`<game_dir>/oneclient_diag_recording_staging.json`)
/// along with its referenced singleplayer world (`<game_dir>/saves/<world_folder>`) into `dest_root`.
///
/// Returns `Ok(None)` when no staged recording exists.
pub fn import_staged_recording(
    game_dir: &Path,
    fallback_mc_version: &str,
    dest_root: &Path,
) -> io::Result<Option<DiagnosticScenario>> {
    let staging_path = game_dir.join(BENCHMARK_RECORDING_STAGING_FILE);
    if !staging_path.is_file() {
        return Ok(None);
    }

    let raw = fs::read(&staging_path)?;
    let mut recording: DiagnosticRecording = serde_json::from_slice(&raw).map_err(|err| {
        io::Error::new(
            io::ErrorKind::InvalidData,
            format!("Invalid staged benchmark recording JSON: {err}"),
        )
    })?;

    if recording.ticks.is_empty() {
        let _ = fs::remove_file(&staging_path);
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "Recorded benchmark contained 0 ticks.",
        ));
    }

    let world_folder = recording.world_folder.trim().to_string();
    if world_folder.is_empty() {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "Recorded benchmark did not specify a singleplayer world folder.",
        ));
    }

    let source_world = game_dir.join("saves").join(&world_folder);
    let initial_snapshot_path = recording
        .initial_world_dir
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(|rel| game_dir.join(rel))
        .filter(|p| p.join("level.dat").is_file());

    if initial_snapshot_path.is_none() && !source_world.join("level.dat").is_file() {
        return Err(io::Error::new(
            io::ErrorKind::NotFound,
            format!(
                "Recorded world '{}' was not found in {}",
                world_folder,
                game_dir.join("saves").display()
            ),
        ));
    }

    if recording.mc_version.trim().is_empty() {
        recording.mc_version = fallback_mc_version.trim().to_string();
    }
    let display_name = if recording.name.trim().is_empty() {
        world_folder.clone()
    } else {
        recording.name.trim().to_string()
    };
    recording.name = display_name.clone();

    let now_unix = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map_or(0, |d| d.as_secs());
    let slug = sanitize_scenario_slug(&display_name);
    let scenario_id = format!("{slug}_{now_unix}");

    fs::create_dir_all(dest_root)?;
    let scenario_dir = dest_root.join(&scenario_id);
    if scenario_dir.exists() {
        let _ = fs::remove_dir_all(&scenario_dir);
    }
    let world_dir = scenario_dir.join(SCENARIO_WORLD_DIR_NAME);
    if let Some(ref initial_dir) = initial_snapshot_path {
        copy_world_dir_filtered(initial_dir, &world_dir)?;
        if source_world.is_dir() {
            let modified_set: HashSet<(i32, i32)> = recording
                .modified_chunks
                .iter()
                .map(|c| (c[0], c[1]))
                .collect();
            let mut pregen_set = BTreeSet::new();
            let _ = merge_new_untouched_mca_chunks(
                &source_world,
                &world_dir,
                &modified_set,
                &mut pregen_set,
            );
            recording.pregen_chunks = pregen_set.into_iter().map(|(x, z)| [x, z]).collect();
        }
    } else {
        copy_world_dir_filtered(&source_world, &world_dir)?;
    }
    recording.initial_world_dir = None;
    recording.modified_chunks.clear();

    let recording_path = scenario_dir.join(SCENARIO_RECORDING_FILE);
    fs::write(&recording_path, serde_json::to_vec_pretty(&recording)?)?;

    let duration_secs = recording.duration_secs();
    let tick_count = recording.ticks.len();
    let description = format!(
        "Recorded in '{}' ({}s · {} ticks · MC {})",
        world_folder, duration_secs, tick_count, recording.mc_version
    );
    let manifest = DiagnosticScenarioManifest {
        id: scenario_id.clone(),
        name: display_name.clone(),
        mc_version: recording.mc_version.clone(),
        duration_secs,
        tick_count,
        created_at_unix: now_unix,
        is_preset: false,
        description: description.clone(),
    };
    fs::write(
        scenario_dir.join(SCENARIO_MANIFEST_FILE),
        serde_json::to_vec_pretty(&manifest)?,
    )?;

    let _ = fs::remove_file(&staging_path);
    if let Some(initial_dir) = initial_snapshot_path {
        let _ = fs::remove_dir_all(initial_dir);
    }

    Ok(Some(DiagnosticScenario {
        id: scenario_id,
        name: display_name,
        mc_version: recording.mc_version,
        duration_secs,
        tick_count,
        created_at_unix: now_unix,
        is_preset: false,
        description,
        scenario_dir,
        world_dir,
        recording_path,
    }))
}

fn sanitize_scenario_slug(name: &str) -> String {
    let mut out = String::new();
    for ch in name.chars() {
        if ch.is_ascii_alphanumeric() {
            out.push(ch.to_ascii_lowercase());
        } else if (ch == ' ' || ch == '-' || ch == '_') && !out.ends_with('_') && !out.is_empty() {
            out.push('_');
        }
    }
    let trimmed = out.trim_matches('_').to_string();
    if trimmed.is_empty() {
        "benchmark".to_string()
    } else if trimmed.len() > 36 {
        trimmed[..36].trim_end_matches('_').to_string()
    } else {
        trimmed
    }
}

fn copy_world_dir_filtered(src: &Path, dst: &Path) -> io::Result<()> {
    fs::create_dir_all(dst)?;
    for entry in fs::read_dir(src)? {
        let entry = entry?;
        let name = entry.file_name();
        let name_str = name.to_string_lossy();
        if name_str == "session.lock" || name_str == ".oneclient_diag_temp" {
            continue;
        }
        let src_path = entry.path();
        let dst_path = dst.join(&name);
        let file_type = entry.file_type()?;
        if file_type.is_dir() {
            copy_world_dir_filtered(&src_path, &dst_path)?;
        } else if file_type.is_file() {
            fs::copy(&src_path, &dst_path)?;
        }
    }
    Ok(())
}

const ANVIL_SECTOR_BYTES: usize = 4096;
const ANVIL_HEADER_BYTES: usize = 8192;

/// Walks all `.mca` region files in `end_world` (`region/`, `entities/`, `poi/`, etc.) and
/// copies only chunks that did NOT exist in `initial_world` AND were NOT in `modified_chunks`.
/// Any brand-new chunk that *was* in `modified_chunks` is recorded in `pregen_out` so replay
/// can cleanly pre-generate it from the world seed during warmup.
fn merge_new_untouched_mca_chunks(
    end_world: &Path,
    initial_world: &Path,
    modified_chunks: &HashSet<(i32, i32)>,
    pregen_out: &mut BTreeSet<(i32, i32)>,
) -> io::Result<()> {
    merge_mca_dir_recursive(end_world, end_world, initial_world, modified_chunks, pregen_out)
}

fn merge_mca_dir_recursive(
    root: &Path,
    current: &Path,
    dst_root: &Path,
    modified_chunks: &HashSet<(i32, i32)>,
    pregen_out: &mut BTreeSet<(i32, i32)>,
) -> io::Result<()> {
    for entry in fs::read_dir(current)? {
        let entry = entry?;
        let path = entry.path();
        let ft = entry.file_type()?;
        if ft.is_dir() {
            merge_mca_dir_recursive(root, &path, dst_root, modified_chunks, pregen_out)?;
            continue;
        }
        if !ft.is_file() {
            continue;
        }
        let Some(file_name) = path.file_name().and_then(|n| n.to_str()) else {
            continue;
        };
        let Some((rx, rz)) = parse_mca_region_coords(file_name) else {
            continue;
        };
        let Ok(rel) = path.strip_prefix(root) else {
            continue;
        };
        let dst_path = dst_root.join(rel);
        let is_terrain_region = rel
            .parent()
            .and_then(|p| p.file_name())
            .and_then(|n| n.to_str())
            == Some("region");
        let _ = merge_single_mca_file(
            &path,
            &dst_path,
            rx,
            rz,
            is_terrain_region,
            modified_chunks,
            pregen_out,
        );
    }
    Ok(())
}

fn parse_mca_region_coords(file_name: &str) -> Option<(i32, i32)> {
    let stripped = file_name.strip_prefix("r.")?.strip_suffix(".mca")?;
    let (x_str, z_str) = stripped.split_once('.')?;
    let rx = x_str.parse::<i32>().ok()?;
    let rz = z_str.parse::<i32>().ok()?;
    Some((rx, rz))
}

fn merge_single_mca_file(
    src_path: &Path,
    dst_path: &Path,
    rx: i32,
    rz: i32,
    record_pregen: bool,
    modified_chunks: &HashSet<(i32, i32)>,
    pregen_out: &mut BTreeSet<(i32, i32)>,
) -> io::Result<()> {
    let src_bytes = fs::read(src_path)?;
    if src_bytes.len() < ANVIL_HEADER_BYTES {
        return Ok(());
    }

    let mut dst_bytes = if dst_path.is_file() {
        let existing = fs::read(dst_path)?;
        if existing.len() < ANVIL_HEADER_BYTES {
            vec![0u8; ANVIL_HEADER_BYTES]
        } else {
            existing
        }
    } else {
        vec![0u8; ANVIL_HEADER_BYTES]
    };

    let rem = dst_bytes.len() % ANVIL_SECTOR_BYTES;
    if rem != 0 {
        dst_bytes.resize(dst_bytes.len() + (ANVIL_SECTOR_BYTES - rem), 0);
    }

    let mut changed = false;
    for idx in 0..1024usize {
        let loc_off = idx * 4;
        let dst_loc = u32::from_be_bytes([
            dst_bytes[loc_off],
            dst_bytes[loc_off + 1],
            dst_bytes[loc_off + 2],
            dst_bytes[loc_off + 3],
        ]);
        // Always keep chunks that already existed in the initial snapshot.
        if dst_loc != 0 {
            continue;
        }

        let src_loc = u32::from_be_bytes([
            src_bytes[loc_off],
            src_bytes[loc_off + 1],
            src_bytes[loc_off + 2],
            src_bytes[loc_off + 3],
        ]);
        if src_loc == 0 {
            continue;
        }

        let local_x = i32::try_from(idx % 32).unwrap_or(0);
        let local_z = i32::try_from(idx / 32).unwrap_or(0);
        let cx = rx.saturating_mul(32).saturating_add(local_x);
        let cz = rz.saturating_mul(32).saturating_add(local_z);
        if modified_chunks.contains(&(cx, cz)) {
            if record_pregen {
                pregen_out.insert((cx, cz));
            }
            continue;
        }

        let src_sector_offset = (src_loc >> 8) as usize;
        let src_sector_count = (src_loc & 0xFF) as usize;
        if src_sector_offset < 2 || src_sector_count == 0 {
            continue;
        }
        let byte_start = src_sector_offset.saturating_mul(ANVIL_SECTOR_BYTES);
        let byte_len = src_sector_count.saturating_mul(ANVIL_SECTOR_BYTES);
        let Some(chunk_slice) = src_bytes.get(byte_start..byte_start.saturating_add(byte_len)) else {
            continue;
        };

        let new_sector_offset = dst_bytes.len() / ANVIL_SECTOR_BYTES;
        if new_sector_offset > 0x00FF_FFFF {
            continue;
        }
        let Ok(new_loc_offset) = u32::try_from(new_sector_offset) else {
            continue;
        };
        let Ok(new_loc_count) = u32::try_from(src_sector_count) else {
            continue;
        };
        let new_loc = (new_loc_offset << 8) | (new_loc_count & 0xFF);
        dst_bytes.extend_from_slice(chunk_slice);
        dst_bytes[loc_off..loc_off + 4].copy_from_slice(&new_loc.to_be_bytes());
        let ts_off = ANVIL_SECTOR_BYTES + loc_off;
        dst_bytes[ts_off..ts_off + 4].copy_from_slice(&src_bytes[ts_off..ts_off + 4]);
        changed = true;
    }

    if changed {
        if let Some(parent) = dst_path.parent() {
            fs::create_dir_all(parent)?;
        }
        fs::write(dst_path, dst_bytes)?;
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use std::sync::atomic::{AtomicU64, Ordering};

    use super::*;

    static TEMP_SEQ: AtomicU64 = AtomicU64::new(0);

    struct Scratch(PathBuf);

    impl Scratch {
        fn new(label: &str) -> Self {
            let id = TEMP_SEQ.fetch_add(1, Ordering::Relaxed);
            let path = std::env::temp_dir().join(format!(
                "oneclient_diag_scenarios_{label}_{}_{id}",
                std::process::id()
            ));
            let _ = fs::remove_dir_all(&path);
            fs::create_dir_all(&path).expect("create scratch dir");
            Self(path)
        }

        fn path(&self) -> &Path {
            &self.0
        }
    }

    impl Drop for Scratch {
        fn drop(&mut self) {
            let _ = fs::remove_dir_all(&self.0);
        }
    }

    #[test]
    fn imports_staged_recording_copies_world_excluding_lock_and_discovers_it() {
        let scratch = Scratch::new("import");
        let game_dir = scratch.path().join("game");
        let world_dir = game_dir.join("saves").join("My Test World");
        fs::create_dir_all(world_dir.join("region")).unwrap();
        fs::write(world_dir.join("level.dat"), b"fake-nbt").unwrap();
        fs::write(world_dir.join("session.lock"), b"locked").unwrap();
        fs::write(world_dir.join("region").join("r.0.0.mca"), b"chunks").unwrap();

        let staged = DiagnosticRecording {
            version: 1,
            name: "Village Sprint".to_string(),
            world_folder: "My Test World".to_string(),
            mc_version: String::new(),
            initial_world_dir: None,
            start_day_time: Some(6000),
            start_weather: Some("clear".to_string()),
            modified_chunks: Vec::new(),
            pregen_chunks: Vec::new(),
            ticks: (0..45)
                .map(|t| DiagnosticRecordingTick {
                    tick: t,
                    x: f64::from(t) * 0.2,
                    y: 70.0,
                    z: -10.0,
                    yaw: 90.0,
                    pitch: 5.0,
                    perspective: if t > 20 { 1 } else { 0 },
                    flags: TICK_FLAG_SPRINT,
                    hotbar: 0,
                    keys: if t == 10 {
                        vec!["key.attack".to_string()]
                    } else {
                        Vec::new()
                    },
                    slot_items: Vec::new(),
                })
                .collect(),
        };
        fs::write(
            game_dir.join(BENCHMARK_RECORDING_STAGING_FILE),
            serde_json::to_vec(&staged).unwrap(),
        )
        .unwrap();

        let dest_root = scratch.path().join("scenarios");
        let imported = import_staged_recording(&game_dir, "26.3", &dest_root)
            .expect("import succeeds")
            .expect("scenario returned");

        assert_eq!(imported.name, "Village Sprint");
        assert_eq!(imported.mc_version, "26.3");
        assert_eq!(imported.tick_count, 45);
        assert_eq!(imported.duration_secs, 3);
        assert!(!imported.is_preset);
        assert!(imported.world_dir.join("level.dat").is_file());
        assert!(imported.world_dir.join("region").join("r.0.0.mca").is_file());
        assert!(!imported.world_dir.join("session.lock").exists());
        assert!(imported.recording_path.is_file());
        assert!(!game_dir.join(BENCHMARK_RECORDING_STAGING_FILE).exists());

        let discovered = discover_diagnostic_scenarios_in(None, Some(&dest_root));
        assert_eq!(discovered.len(), 1);
        assert_eq!(discovered[0].id, imported.id);
        assert_eq!(discovered[0].display_label(), "Village Sprint (3s · MC 26.3)");
    }

    #[test]
    fn discovers_presets_before_user_recordings() {
        let scratch = Scratch::new("order");
        let presets = scratch.path().join("presets");
        let user = scratch.path().join("scenarios");

        for (root, id, name, ts) in [
            (&presets, "preset_a", "Default Flyover", 100),
            (&user, "user_old", "Old Run", 200),
            (&user, "user_new", "New Run", 300),
        ] {
            let dir = root.join(id);
            fs::create_dir_all(dir.join("world")).unwrap();
            fs::write(dir.join("world").join("level.dat"), b"nbt").unwrap();
            fs::write(dir.join("recording.json"), br#"{"version":1,"ticks":[{"t":0,"x":0,"y":64,"z":0,"yaw":0,"pitch":0}]}"#).unwrap();
            let manifest = DiagnosticScenarioManifest {
                id: id.to_string(),
                name: name.to_string(),
                mc_version: "26.3".to_string(),
                duration_secs: 15,
                tick_count: 300,
                created_at_unix: ts,
                is_preset: false,
                description: String::new(),
            };
            fs::write(dir.join("manifest.json"), serde_json::to_vec(&manifest).unwrap()).unwrap();
        }

        let all = discover_diagnostic_scenarios_in(Some(&presets), Some(&user));
        assert_eq!(all.len(), 3);
        assert_eq!(all[0].id, "preset_a");
        assert!(all[0].is_preset);
        assert_eq!(all[0].display_label(), "[Preset] Default Flyover (15s · MC 26.3)");
        assert_eq!(all[1].id, "user_new");
        assert_eq!(all[2].id, "user_old");
    }

    fn build_fake_mca(chunks: &[(usize, usize, u8, u32)]) -> Vec<u8> {
        let mut buf = vec![0u8; ANVIL_HEADER_BYTES];
        for &(lx, lz, fill, ts) in chunks {
            let idx = (lx & 31) + (lz & 31) * 32;
            let sector_offset = u32::try_from(buf.len() / ANVIL_SECTOR_BYTES).unwrap();
            let loc = (sector_offset << 8) | 1;
            buf[idx * 4..idx * 4 + 4].copy_from_slice(&loc.to_be_bytes());
            let ts_off = ANVIL_SECTOR_BYTES + idx * 4;
            buf[ts_off..ts_off + 4].copy_from_slice(&ts.to_be_bytes());
            buf.extend(std::iter::repeat_n(fill, ANVIL_SECTOR_BYTES));
        }
        buf
    }

    fn read_mca_chunk_fill(mca: &[u8], lx: usize, lz: usize) -> Option<u8> {
        let idx = (lx & 31) + (lz & 31) * 32;
        let loc = u32::from_be_bytes([
            mca[idx * 4],
            mca[idx * 4 + 1],
            mca[idx * 4 + 2],
            mca[idx * 4 + 3],
        ]);
        if loc == 0 {
            return None;
        }
        let sector = (loc >> 8) as usize;
        mca.get(sector * ANVIL_SECTOR_BYTES).copied()
    }

    #[test]
    fn imports_initial_snapshot_merges_untouched_new_chunks_and_flags_modified_new_chunks() {
        let scratch = Scratch::new("initial_merge");
        let game_dir = scratch.path().join("game");
        let initial_dir = game_dir.join("oneclient_diag_initial_world");
        let end_dir = game_dir.join("saves").join("Survival Bench");

        fs::create_dir_all(initial_dir.join("region")).unwrap();
        fs::create_dir_all(end_dir.join("region")).unwrap();

        fs::write(initial_dir.join("level.dat"), b"initial-level-dat").unwrap();
        fs::write(end_dir.join("level.dat"), b"end-level-dat").unwrap();

        // Chunk (0,0) existed at /diag rec (fill 0x11) and was edited during recording (0x99).
        // Chunk (1,0) is brand-new & untouched (0x22) -> MUST be merged into scenario.
        // Chunk (2,0) is brand-new & modified (0x33) -> MUST NOT be merged, MUST go to pregen_chunks.
        fs::write(
            initial_dir.join("region").join("r.0.0.mca"),
            build_fake_mca(&[(0, 0, 0x11, 100)]),
        )
        .unwrap();
        fs::write(
            end_dir.join("region").join("r.0.0.mca"),
            build_fake_mca(&[(0, 0, 0x99, 200), (1, 0, 0x22, 201), (2, 0, 0x33, 202)]),
        )
        .unwrap();

        let staged = DiagnosticRecording {
            version: 1,
            name: "Mining Run".to_string(),
            world_folder: "Survival Bench".to_string(),
            mc_version: "26.3".to_string(),
            initial_world_dir: Some("oneclient_diag_initial_world".to_string()),
            start_day_time: Some(1000),
            start_weather: Some("clear".to_string()),
            modified_chunks: vec![[0, 0], [2, 0]],
            pregen_chunks: Vec::new(),
            ticks: vec![DiagnosticRecordingTick {
                tick: 0,
                x: 0.0,
                y: 64.0,
                z: 0.0,
                yaw: 0.0,
                pitch: 0.0,
                perspective: 0,
                flags: 0,
                hotbar: 0,
                keys: vec!["key.attack".to_string()],
                slot_items: vec!["0=minecraft:diamond_pickaxe".to_string()],
            }],
        };
        fs::write(
            game_dir.join(BENCHMARK_RECORDING_STAGING_FILE),
            serde_json::to_vec(&staged).unwrap(),
        )
        .unwrap();

        let dest_root = scratch.path().join("scenarios");
        let imported = import_staged_recording(&game_dir, "26.3", &dest_root)
            .expect("import succeeds")
            .expect("scenario returned");

        assert_eq!(
            fs::read(imported.world_dir.join("level.dat")).unwrap(),
            b"initial-level-dat"
        );
        assert!(!initial_dir.exists(), "initial staging dir should be cleaned up");

        let merged_mca = fs::read(imported.world_dir.join("region").join("r.0.0.mca")).unwrap();
        assert_eq!(read_mca_chunk_fill(&merged_mca, 0, 0), Some(0x11));
        assert_eq!(read_mca_chunk_fill(&merged_mca, 1, 0), Some(0x22));
        assert_eq!(read_mca_chunk_fill(&merged_mca, 2, 0), None);

        let saved_rec: DiagnosticRecording =
            serde_json::from_slice(&fs::read(&imported.recording_path).unwrap()).unwrap();
        assert!(saved_rec.initial_world_dir.is_none());
        assert!(saved_rec.modified_chunks.is_empty());
        assert_eq!(saved_rec.pregen_chunks, vec![[2, 0]]);
    }
}
