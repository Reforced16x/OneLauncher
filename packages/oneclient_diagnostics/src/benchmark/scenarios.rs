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
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub start_day_time: Option<i64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub start_weather: Option<String>,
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
    if !source_world.join("level.dat").is_file() {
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
    copy_world_dir_filtered(&source_world, &world_dir)?;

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
            start_day_time: Some(6000),
            start_weather: Some("clear".to_string()),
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
}
