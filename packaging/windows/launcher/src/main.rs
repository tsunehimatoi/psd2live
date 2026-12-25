//! Native Windows console CLI launcher for PSD2Live (`p2l`, `p2l-desktop`, `p2l-cli`, `p2l-mcp`, `psd2live`).
//!
//! Lives in `{install_dir}\bin\` (added to PATH) while the desktop GUI executable `{install_dir}\PSD2Live.exe`
//! remains a `WINDOWS_GUI` binary with no console window flash. Routes based on executable stem:
//! - `p2l-desktop`: always spawns `..\PSD2Live.exe` detached and returns immediately.
//! - `p2l-cli`: always runs `HeadlessMainKt` (or `app\psd2live-headless.jar`) in the current console.
//! - `p2l-mcp`: prepends `mcp` and runs in the current console (ideal for MCP stdio hosts).
//! - `p2l` / `psd2live`: opens the desktop GUI detached when invoked with no arguments or only project/source
//!   files (`.psd2live`, `.p2l`, `.psd`, `.cmo3`); otherwise runs CLI in the current console reusing `PSD2Live.cfg`
//!   and the JDK 25 AOT cache.

use std::env;
use std::ffi::OsString;
use std::fs;
use std::path::Path;
use std::process::{Command, ExitCode, Stdio};

const CLI_SUBCOMMANDS: &[&str] = &[
    "mcp",
    "companion",
    "server",
    "call",
    "help",
    "export",
    "targets",
    "animation",
    "cubism",
];

const GUI_FILE_EXTENSIONS: &[&str] = &[".psd2live", ".p2l", ".psd", ".cmo3"];

fn main() -> ExitCode {
    let exe_path = match env::current_exe() {
        Ok(p) => p,
        Err(err) => {
            eprintln!("p2l launcher: failed to locate current executable: {err}");
            return ExitCode::from(1);
        }
    };
    let stem = exe_path
        .file_stem()
        .and_then(|s| s.to_str())
        .unwrap_or("p2l")
        .to_ascii_lowercase();

    let bin_dir = match exe_path.parent() {
        Some(dir) => dir,
        None => {
            eprintln!("p2l launcher: invalid executable path: {}", exe_path.display());
            return ExitCode::from(1);
        }
    };
    let root_dir = bin_dir.parent().unwrap_or(bin_dir);
    let args: Vec<OsString> = env::args_os().skip(1).collect();

    let gui_exe = root_dir.join("PSD2Live.exe");
    let app_dir = root_dir.join("app");
    let cfg_path = app_dir.join("PSD2Live.cfg");
    let headless_jar = app_dir.join("psd2live-headless.jar");
    let java_exe = root_dir.join("runtime").join("bin").join("java.exe");

    match stem.as_str() {
        "p2l-desktop" => launch_gui(&gui_exe, &args),
        "p2l-cli" => {
            if headless_jar.is_file() && !cfg_path.is_file() {
                run_headless_jar(&java_exe, &headless_jar, &args)
            } else {
                run_desktop_jvm(&java_exe, root_dir, &app_dir, &cfg_path, &gui_exe, true, &args)
            }
        }
        "p2l-mcp" => {
            let mut mcp_args = Vec::with_capacity(args.len() + 1);
            mcp_args.push(OsString::from("mcp"));
            mcp_args.extend(args);
            if headless_jar.is_file() && !cfg_path.is_file() {
                run_headless_jar(&java_exe, &headless_jar, &mcp_args)
            } else {
                // `MainKt` dispatches `mcp` straight to headless CLI without initializing GUI,
                // while retaining JDK 25 AOT cache compatibility.
                run_desktop_jvm(&java_exe, root_dir, &app_dir, &cfg_path, &gui_exe, false, &mcp_args)
            }
        }
        _ => {
            if headless_jar.is_file() && !cfg_path.is_file() {
                run_headless_jar(&java_exe, &headless_jar, &args)
            } else if gui_exe.is_file() && should_launch_gui(&args) {
                launch_gui(&gui_exe, &args)
            } else {
                run_desktop_jvm(&java_exe, root_dir, &app_dir, &cfg_path, &gui_exe, false, &args)
            }
        }
    }
}

fn should_launch_gui(args: &[OsString]) -> bool {
    if args.is_empty() {
        return true;
    }
    args.iter().all(|raw| {
        let Some(text) = raw.to_str() else {
            return false;
        };
        if text.is_empty() || text.starts_with('-') {
            return false;
        }
        let lower = text.to_ascii_lowercase();
        if CLI_SUBCOMMANDS.iter().any(|cmd| *cmd == lower) {
            return false;
        }
        GUI_FILE_EXTENSIONS.iter().any(|ext| lower.ends_with(ext))
    })
}

fn launch_gui(gui_exe: &Path, args: &[OsString]) -> ExitCode {
    if !gui_exe.is_file() {
        eprintln!(
            "p2l-desktop requires the desktop PSD2Live installation (missing {}).",
            gui_exe.display()
        );
        return ExitCode::from(2);
    }
    match Command::new(gui_exe)
        .args(args)
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .spawn()
    {
        Ok(_) => ExitCode::SUCCESS,
        Err(err) => {
            eprintln!("Failed to launch {}: {err}", gui_exe.display());
            ExitCode::from(1)
        }
    }
}

fn run_headless_jar(java_exe: &Path, jar_path: &Path, args: &[OsString]) -> ExitCode {
    if !java_exe.is_file() {
        eprintln!("Bundled Java runtime not found: {}", java_exe.display());
        return ExitCode::from(1);
    }
    let mut cmd = Command::new(java_exe);
    cmd.arg("-Djava.awt.headless=true")
        .arg("--enable-native-access=ALL-UNNAMED")
        .arg("-jar")
        .arg(jar_path)
        .args(args)
        .stdin(Stdio::inherit())
        .stdout(Stdio::inherit())
        .stderr(Stdio::inherit());
    exec_and_wait(cmd)
}

fn run_desktop_jvm(
    java_exe: &Path,
    root_dir: &Path,
    app_dir: &Path,
    cfg_path: &Path,
    gui_exe: &Path,
    force_headless: bool,
    args: &[OsString],
) -> ExitCode {
    if !java_exe.is_file() {
        eprintln!("Bundled Java runtime not found: {}", java_exe.display());
        return ExitCode::from(1);
    }

    let cfg_text = fs::read_to_string(cfg_path).unwrap_or_default();
    let app_str = app_dir.to_string_lossy();
    let root_str = root_dir.to_string_lossy();

    let mut main_class = String::from("io.github.psd2live.MainKt");
    let mut classpath_entries: Vec<String> = Vec::new();
    let mut jvm_opts: Vec<String> = Vec::new();

    for raw_line in cfg_text.lines() {
        let line = raw_line.trim();
        if let Some(val) = line.strip_prefix("app.mainclass=") {
            let expanded = expand_cfg_value(val, &app_str, &root_str);
            if !expanded.is_empty() {
                main_class = expanded;
            }
        } else if let Some(val) = line.strip_prefix("app.classpath=") {
            let expanded = expand_cfg_value(val, &app_str, &root_str).replace('/', "\\");
            if !expanded.is_empty() {
                classpath_entries.push(expanded);
            }
        } else if let Some(val) = line.strip_prefix("java-options=") {
            let expanded = expand_cfg_value(val, &app_str, &root_str);
            if expanded.is_empty() || expanded.starts_with("-Djpackage.app-path=") {
                continue;
            }
            if force_headless && expanded.starts_with("-XX:AOT") {
                continue;
            }
            jvm_opts.push(expanded);
        }
    }

    if force_headless {
        main_class = String::from("io.github.psd2live.HeadlessMainKt");
        if !jvm_opts.iter().any(|o| o.starts_with("-Djava.awt.headless=")) {
            jvm_opts.push(String::from("-Djava.awt.headless=true"));
        }
    }

    let required_defaults = [
        String::from("-XX:+UseG1GC"),
        String::from("-XX:MaxGCPauseMillis=15"),
        String::from("-XX:+UseCompactObjectHeaders"),
        String::from("-XX:MaxRAMPercentage=50"),
        String::from("--enable-native-access=ALL-UNNAMED"),
        String::from("--sun-misc-unsafe-memory-access=allow"),
        String::from("-Dfile.encoding=UTF-8"),
        String::from("-Dsun.java2d.uiScale.enabled=true"),
        format!("-Dcompose.application.resources.dir={}\\resources", app_str),
        format!("-Dskiko.library.path={}", app_str),
        String::from("-Dcompose.application.configure.swing.globals=true"),
    ];
    for opt in required_defaults {
        let exists = if let Some((prefix, _)) = opt.split_once('=') {
            let needle = format!("{prefix}=");
            jvm_opts.iter().any(|existing| existing.starts_with(&needle))
        } else {
            jvm_opts.iter().any(|existing| existing == &opt)
        };
        if !exists {
            jvm_opts.push(opt);
        }
    }
    jvm_opts.push(format!("-Djpackage.app-path={}", gui_exe.to_string_lossy()));

    if !force_headless {
        let aot_file = app_dir.join("psd2live.aot");
        if !aot_file.is_file() {
            jvm_opts.retain(|opt| !opt.starts_with("-XX:AOT"));
        } else if !jvm_opts.iter().any(|opt| opt.starts_with("-XX:AOTCache=")) {
            jvm_opts.push(String::from("-XX:AOTMode=auto"));
            jvm_opts.push(format!("-XX:AOTCache={}", aot_file.to_string_lossy()));
        }
    }

    let classpath = if !classpath_entries.is_empty() {
        classpath_entries.join(";")
    } else {
        let compact_jar = app_dir.join("psd2live-classpath.jar");
        if compact_jar.is_file() {
            compact_jar.to_string_lossy().into_owned()
        } else {
            format!("{}\\*", app_str)
        }
    };

    let mut cmd = Command::new(java_exe);
    cmd.args(&jvm_opts)
        .arg("-cp")
        .arg(&classpath)
        .arg(&main_class)
        .args(args)
        .stdin(Stdio::inherit())
        .stdout(Stdio::inherit())
        .stderr(Stdio::inherit());
    exec_and_wait(cmd)
}

fn expand_cfg_value(raw: &str, app_dir: &str, root_dir: &str) -> String {
    let trimmed = raw.trim();
    let unquoted = if trimmed.len() >= 2 && trimmed.starts_with('"') && trimmed.ends_with('"') {
        &trimmed[1..trimmed.len() - 1]
    } else {
        trimmed
    };
    unquoted
        .replace("$APPDIR/", &format!("{app_dir}\\"))
        .replace("$ROOTDIR/", &format!("{root_dir}\\"))
        .replace("$APPDIR", app_dir)
        .replace("$ROOTDIR", root_dir)
}

fn exec_and_wait(mut cmd: Command) -> ExitCode {
    match cmd.status() {
        Ok(status) => match status.code() {
            Some(code) => ExitCode::from((code & 0xFF) as u8),
            None => ExitCode::from(1),
        },
        Err(err) => {
            eprintln!("p2l launcher: failed to run Java runtime: {err}");
            ExitCode::from(1)
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn os_args(items: &[&str]) -> Vec<OsString> {
        items.iter().map(OsString::from).collect()
    }

    #[test]
    fn bare_and_project_file_args_launch_gui() {
        assert!(should_launch_gui(&[]));
        assert!(should_launch_gui(&os_args(&["character.psd2live"])));
        assert!(should_launch_gui(&os_args(&["C:\\models\\hero.p2l"])));
        assert!(should_launch_gui(&os_args(&["model.psd", "rig.cmo3"])));
    }

    #[test]
    fn cli_subcommands_and_flags_stay_in_console() {
        assert!(!should_launch_gui(&os_args(&["--help"])));
        assert!(!should_launch_gui(&os_args(&["targets"])));
        assert!(!should_launch_gui(&os_args(&["mcp", "stdio"])));
        assert!(!should_launch_gui(&os_args(&["export", "a.p2l", "--target", "p2lrt"])));
        assert!(!should_launch_gui(&os_args(&["call", "workspace_overview"])));
        assert!(!should_launch_gui(&os_args(&["server", "start", "--daemon"])));
        assert!(!should_launch_gui(&os_args(&["companion"])));
        assert!(!should_launch_gui(&os_args(&["readme.txt"])));
    }

    #[test]
    fn expands_cfg_placeholders() {
        assert_eq!(
            expand_cfg_value("\"$APPDIR/psd2live.aot\"", "C:\\App\\app", "C:\\App"),
            "C:\\App\\app\\psd2live.aot"
        );
        assert_eq!(
            expand_cfg_value("$ROOTDIR\\PSD2Live.exe", "C:\\App\\app", "C:\\App"),
            "C:\\App\\PSD2Live.exe"
        );
    }
}
