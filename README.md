<div align="center">

<img src=".github/media/RepoBanner.png" alt="Repository Banner" />

# OneClient Performance Diagnostics Suite

**Fork of [Polyfrost/OneLauncher](https://github.com/Polyfrost/OneLauncher) adding a native, one-click automated performance troubleshooting & benchmarking system (Rust + Java).**

[**View Full Contribution Diff (`f55c888c...main`)**](https://github.com/Reforced16x/OneLauncher/compare/f55c888c...main) ·
[**Core Engine (`oneclient_diagnostics`)**](./packages/oneclient_diagnostics/) ·
[**Async Runner**](./packages/oneclient_core/src/diagnostics_runner.rs) ·
[**External Launcher Scanner**](./packages/oneclient_core/src/diagnostics_external.rs) ·
[**Desktop UI**](./packages/oneclient_app/src/view/app/cluster/diagnostics.rs)

</div>

---

## What Problem This Solves

Modded desktop games like Minecraft frequently suffer sudden frame-rate drops, stuttering, or crashes caused by conflicting plugins/mods, misconfigured graphics settings, or poor memory allocation. Traditionally, finding the root cause takes hours of manual trial-and-error: disabling mods one by one, restarting the game repeatedly, collecting logs, and comparing settings.

This project embeds a **one-click automated diagnostic suite** directly into the OneClient launcher. It inspects the user's hardware and configuration, automatically runs controlled A/B comparison tests inside the game, restores every single user file untouched afterward (even if the app crashes mid-run), and produces a clean, privacy-redacted report that can be shared with a single URL.

## At a Glance

| Metric | Details |
| :--- | :--- |
| **Contribution Scope** | 20 feature commits, 84 files changed (`+20,596 / -71` lines of Rust & Java), 68 automated unit/integration tests |
| **Audit Speed** | Sub-millisecond (`< 1 ms`) native hardware & GPU topology probe via Win32 DXGI FFI |
| **Safety & Recovery** | Atomic crash-recovery journal & byte-exact restoration of user mods, configs, and worlds |
| **Privacy-First** | Sensitive scopes (background processes, external launcher configs, cross-launcher tests) are **opt-in (unchecked by default)**, with automatic username/path redaction before upload |
| **Cross-Launcher Support** | Auto-detects **11 Minecraft launchers** (Modrinth App, Prism/MultiMC, Pandora, Lunar, Feather, CurseForge, ATLauncher, GDLauncher, NoRiskClient, Badlion, official `.minecraft`) plus manual folder selection |

## How It Works

```mermaid
flowchart LR
    Audit["1. Hardware & Config Audit (<1 ms)"] --> Plan["2. Automated Multi-Pass Isolation"] --> Restore["3. Crash-Safe Auto-Restore"] --> Report["4. Privacy-Redacted Report"]
```

1. **Hardware & Config Audit (`< 1 ms`):** Detects discrete/integrated/hybrid GPUs and physical system memory, advises on memory budgets, and (only if opted in) checks background processes, Windows startup apps, and performance mod configs.
2. **Automated Multi-Pass Isolation:** Runs unattended comparison passes—**Standard (3-Pass)** (*Current Profile* -> *External mods disabled* -> *Safe Mode*), **Advanced (5-Pass)** cumulative category isolation, or **Custom** subsets—plus optional **OpenGL vs. Vulkan** A/B testing and isolated **Cross-Launcher** shadow benchmarks.
3. **Crash-Safe Auto-Restore:** Snapshots raw bytes of `options.txt`, mod configs, and mod states into an atomic recovery journal before mutating anything. Whether a run finishes normally, is cancelled via *Stop & Restore*, or the launcher is force-killed mid-run, user state is restored byte-for-byte.
4. **Privacy-Redacted Report:** Captures frame-rate metrics (Average FPS & time-weighted 1% Low FPS), server tick time (MSPT), memory/GC stats, F3 debug data, and Spark profiler links; redacts user home paths; uploads isolated logs and a summary report with a top-of-page **Quick Links** table to `mclo.gs`; and copies the share URL to the clipboard.

## What I Built — Code Architecture Map

| Component | Path | Responsibilities |
| :--- | :--- | :--- |
| **Core Diagnostics Crate** | [`packages/oneclient_diagnostics/`](./packages/oneclient_diagnostics/) | Environment audit (`env_audit`), config scraper (`config_scraper`), multi-pass benchmark planner & world/agent staging (`benchmark`), and report rendering/redaction/upload (`report`). See the [crate README](./packages/oneclient_diagnostics/README.md). |
| **Dual-Namespace Java Agent** | [`packages/oneclient_diagnostics/java_agent/`](./packages/oneclient_diagnostics/java_agent/) | Embedded telemetry harness packaged as `oneclient-diag-benchmark.jar`: Java 8 (`--release 8`) premain entrypoint for legacy instances, plus Java 17 (`--release 17`) runtime and Mixins supporting both Fabric Intermediary (`1.16–1.21.11`) and Mojang unobfuscated (`26.1+`). |
| **Async Orchestrator & Crash Recovery** | [`packages/oneclient_core/src/diagnostics_runner.rs`](./packages/oneclient_core/src/diagnostics_runner.rs) | Multi-pass execution loop, `.oneclient_diag_restore_journal.json` atomic crash-recovery & startup self-healing, diff-only mod swapping, per-pass watchdog timeouts, and mutual exclusion with Mod Bisect & manual launches. |
| **External Launcher Scanner** | [`packages/oneclient_core/src/diagnostics_external.rs`](./packages/oneclient_core/src/diagnostics_external.rs) | Auto-detection across 11 launchers plus manual folder inspection, building isolated temporary shadow clusters that copy the source instance's Java runtime, RAM settings, JVM flags, configs, and mods without modifying the original launcher. |
| **Desktop UI (Freya)** | [`packages/oneclient_app/src/view/app/cluster/diagnostics.rs`](./packages/oneclient_app/src/view/app/cluster/diagnostics.rs) | Native settings row & modal with hardware/RAM summary, Standard/Advanced/Custom pass selector, Graphics API toggle, opt-in privacy checkboxes, external client picker, live progress updates, and instant *Stop & Restore* cancellation. |

## Key Engineering Highlights

- **Sub-Millisecond Native Hardware Probe:** Replaced slow cold PowerShell/WMI calls with direct Win32 DXGI (`CreateDXGIFactory1` / `IDXGIAdapter1::GetDesc1`) and `GetPhysicallyInstalledSystemMemory` FFI, cutting probe latency from over a second down to `< 1 ms`.
- **Dual-Namespace JVM Telemetry Harness:** Decoupled runtime telemetry from compile-time `net.minecraft.*` imports via cached reflection and added both Intermediary (`1.16–1.21.11`) and unobfuscated (`26.1+`) Mixins alongside a Java 8 (`v52`) `-javaagent` premain entrypoint so automated benchmarking works across modern and legacy Minecraft versions.
- **Atomic Crash-Recovery Journal:** Persists raw byte snapshots of `options.txt`, `cwb.json`, `config/spark/config.json`, mod enabled states, and active shadow-cluster IDs to `.oneclient_diag_restore_journal.json` before mutating files, and automatically replays recovery on launcher startup if interrupted.
- **Dependency-Aware Isolation & Graphics API Partitioning:** Parses mod metadata (`fabric.mod.json`, `quilt.mod.json`, `mods.toml`, `mcmod.info`, nested JiJ) in parallel to compute recursive dependency closures, and partitions `VulkanMod` vs. conflicting OpenGL renderers on MC `< 26.2` (or toggles native `preferredGraphicsBackend` on `26.2+`) while leaving user defaults untouched when A/B API testing is Off.
- **Accurate Profiling Metrics:** Uses `/spark profiler start --thread *` to capture render/server/GC threads, waits for Spark upload before shutdown to avoid profiler NPE storms, injects a fresh deterministic non-superflat world before every pass, and computes time-weighted **1% Low FPS** alongside **Average FPS** and **MSPT**.
- **Privacy by Default:** Keeps process auditing, startup app scanning, external launcher config scraping, and cross-client runs strictly opt-in (`false` by default), and redacts both plain (`C:\Users\<name>`) and JSON-escaped (`C:\/Users\/<name>`) paths across reports and isolated `latest.log` uploads.

## Building & Running Tests

The project targets **Rust 1.97** or later ([rustup](https://rustup.rs/)).

```sh
# Run the desktop launcher
cargo run -p oneclient_app

# Run diagnostics crate tests
cargo test -p oneclient_diagnostics

# Run core diagnostics runner tests
cargo test -p oneclient_core --lib diagnostics
```

## Upstream Project

This repository is forked from [**Polyfrost/OneLauncher**](https://github.com/Polyfrost/OneLauncher) (`GPL-3.0-only`). All commits added on top of upstream base `f55c888c` are part of the OneClient Performance Diagnostics Suite.

<details>
<summary><h3>Original Upstream OneClient / OneLauncher README</h3></summary>

<div align="center">

<img src=".github/media/RepoBanner.png" alt="Repository Banner" />

# OneClient  |  OneLauncher
The monorepo containing the code for OneLauncher, OneClient, and their core backend.

OneClient is a Minecraft client featuring fully 100% open-source components, offering many packaged and pre-configured mods in one click.

</div>

## Installing

You can install the latest release of OneClient from our website: [https://polyfrost.org/projects/oneclient](https://polyfrost.org/projects/oneclient)
as well as our [GitHub releases](https://github.com/Polyfrost/OneLauncher/releases/latest).

| Windows (x86_64 & ARM64) | macOS (Intel & Apple Silicon) | Linux (x86_64)                                          |
|--------------------------|-------------------------------|---------------------------------------------------------|
| Installer 🔄      | DMG 🔄                        | AppImage 🔄                                             |
|                  | App Bundle 🔄                 | DEB                                                     |
|                  |                               | RPM                                                     |
|                  |                               | *[RPM (COPR)](https://copr.fedorainfracloud.org/coprs/polyfrost/OneClient/) 🔄 |
|                  |                               | [AUR](https://aur.archlinux.org/packages/oneclient-bin)|
|                  |                               | Flatpak|

> 🔄 = Has support for autoupdating built-in

<details>

<summary><h3>Flatpak Installation</h3></summary>

On most big distros, you can just double-click the .flatpak file to install it. You can also:
1. First, navigate to the folder the .flatpak was downloaded in: (e.g. Downloads)
```
cd Downloads
```
2. You can then install the package: (change filename with the one you downloaded)
```
flatpak install ./OneClient_2.11.0_linux_x86_64.flatpak 
```
</details>
<details>

<summary><h3>COPR Installation</h3></summary>

On supported distributions (RHEL, Fedora, etc.), you can make use of the Fedora COPR instead of using the AppImage or manually installing the RPM file.
1. First, you have to enable the repository:
```
sudo dnf copr enable polyfrost/OneClient
```
2. You can then install the package:
```
sudo dnf install oneclient-bin
```

</details>

## Contributing

We welcome contributions! Please read our [contributing guidelines](CONTRIBUTING.md) before getting started.


### Requirements

The project targets **Rust 1.97** or later. You can install Rust via [rustup](https://rustup.rs/).


### Building & Running

```sh
# Run the app
cargo run -p oneclient_app

# Build a release binary
cargo build -p oneclient_app --release
```


### Packaging / Releasing

Installers are produced with [**cargo-packager**](https://github.com/crabnebula-dev/cargo-packager)
(the standalone bundler spun out of the Tauri bundler). Config lives in
[`packages/oneclient_app/Cargo.toml`](./packages/oneclient_app/Cargo.toml) under
`[package.metadata.packager]`.

```sh
cargo install cargo-packager --locked

# Build the binary, then bundle it for the current OS:
cargo build --release -p oneclient_app
cargo packager --release -p oneclient_app --formats <targets>
#   Windows: nsis      macOS: app,dmg      Linux: deb,appimage
```


### Versioning

The workspace shares a single version, defined in the root [`Cargo.toml`](./Cargo.toml) under `[workspace.package]`.

Versions and release notes come from [Knope](https://knope.tech) change files in [`.changeset/`](./.changeset).
Add one per user-facing change with `knope document-change` (installed via `cargo install knope`). The
`OneClient Release Build` workflow consumes them, bumps the version, writes [`CHANGELOG.md`](./CHANGELOG.md),
and uses the new entry as the GitHub release body, which is what the launcher's changelog page shows.


## Code signing

This program uses free code signing provided by [SignPath.io](https://signpath.io?utm_source=foundation&utm_medium=github&utm_campaign=0install), and a certificate by the [SignPath Foundation](https://signpath.org?utm_source=foundation&utm_medium=github&utm_campaign=0install). We thank them very much to their contributions to OSS software!

</details>
