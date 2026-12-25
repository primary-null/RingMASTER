//! ringmaster-engine: the RingMASTER Engine, read-only hardware, performance and radio reports from a guest or a node.
//!
//! It answers the RingMASTER app over HTTPS with a self-signed certificate the app pins at pairing, and a pairing token
//! the app sends in a header. It has no shell and runs no text it is sent. Hardware and performance numbers come
//! from a fixed list of system files and calls and stay in memory. Each radio endpoint (Linux only) runs one fixed probe
//! script, carried in the binary at build time, and returns its output unchanged. A scan runs only when asked, one at a time,
//! with a time limit. It changes nothing on the system and never reads a saved Wi-Fi password.
//!
//! Usage:
//!   ringmaster-engine init --dir DIR [--force]   create the key, certificate and token (prints the token once)
//!   ringmaster-engine new-token --dir DIR        replace the token (prints the new one once); restart the service to use it
//!   ringmaster-engine fingerprint --dir DIR      print the certificate's SHA-256
//!   ringmaster-engine serve --dir DIR [--as-root]
//!   ringmaster-engine service --dir DIR          the same, under the Windows service manager
//!   ringmaster-engine status --dir DIR           exit 0 when the service answers on its port
//!   ringmaster-engine config-check --dir DIR     check engine.conf and print the settings in effect
//!   ringmaster-engine ready --dir DIR --pid PID [--exe PATH]
//!                                                exit 0 when PID runs PATH (default: this program) and holds the port
//!                                                (Linux)
//!   ringmaster-engine probe [MODE [SECONDS]]     run the probe here and print its output
//!   ringmaster-engine version

mod auth;
mod cert;
mod config;
#[cfg(unix)]
mod facts;
mod http;
mod json;
#[cfg(unix)]
mod linux;
mod metrics;
mod probe;
mod server;
#[cfg(windows)]
mod windows;

use std::path::Path;

pub const VERSION: &str = env!("CARGO_PKG_VERSION");
/// The protocol version. A change the app cannot read raises it; the app refuses an Engine whose api it does not know.
pub const API: u32 = 1;

fn main() {
    let args: Vec<String> = std::env::args().skip(1).collect();
    let code = match args.first().map(String::as_str) {
        Some("init") => with_dir(&args, |dir| init(dir, args.iter().any(|a| a == "--force"))),
        Some("new-token") => with_dir(&args, new_token),
        Some("fingerprint") => with_dir(&args, |dir| match cert::fingerprint_of(&dir.join(cert::CERT_FILE)) {
            Ok(fp) => { println!("{fp}"); 0 }
            Err(e) => fail(&e),
        }),
        Some("serve") => with_dir(&args, |dir| server::serve(dir, args.iter().any(|a| a == "--as-root"), || ())),
        #[cfg(windows)]
        Some("service") => with_dir(&args, windows::service),
        Some("status") => with_dir(&args, server::status),
        Some("config-check") => with_dir(&args, config_check),
        #[cfg(unix)]
        Some("ready") => with_dir(&args, |dir| match option(&args, "--pid").and_then(|p| p.parse().ok()).filter(|p| *p > 0) {
            Some(pid) => server::ready(dir, pid, option(&args, "--exe").map(Path::new)),
            None => fail("--pid is required: the process to check."),
        }),
        Some("probe") => {
            let mode = args.get(1).map(String::as_str).unwrap_or("probe");
            let seconds = args.get(2).and_then(|s| s.parse().ok()).unwrap_or(probe::SCAN_DEFAULT_SECONDS);
            match probe::Mode::parse(mode) {
                Some(m) => {
                    let run = probe::run(m, seconds);
                    print!("{}", String::from_utf8_lossy(&run.output));
                    if run.timed_out { 124 } else { run.exit.unwrap_or(1) }
                }
                None => fail("Modes: probe, bt-scan, wifi-scan."),
            }
        }
        Some("version") | Some("--version") => {
            println!("ringmaster-engine {VERSION} api {API} probe {}", probe::script_sha256());
            0
        }
        _ => {
            eprintln!("Usage: ringmaster-engine init|new-token|fingerprint|serve|status|config-check --dir DIR, ready --dir DIR --pid PID [--exe PATH], probe [MODE [SECONDS]], version");
            2
        }
    };
    std::process::exit(code);
}

fn with_dir(args: &[String], f: impl FnOnce(&Path) -> i32) -> i32 {
    match option(args, "--dir") {
        Some(d) => f(Path::new(d)),
        None => fail("--dir is required."),
    }
}

fn option<'a>(args: &'a [String], name: &str) -> Option<&'a str> {
    args.iter().position(|a| a == name).and_then(|i| args.get(i + 1)).map(String::as_str)
}

fn fail(message: &str) -> i32 {
    eprintln!("ringmaster-engine: {message}");
    1
}

/// Creates the key, the certificate and the token in [dir]. Refuses to replace an existing key without --force, so a
/// second install never breaks a pairing by accident.
fn init(dir: &Path, force: bool) -> i32 {
    let key = dir.join(cert::KEY_FILE);
    if key.exists() && !force {
        return fail("A key already exists here. Use --force to replace it; the app must then be paired again.");
    }
    let (certificate, private_key) = match cert::generate() {
        Ok(pair) => pair,
        Err(e) => return fail(&e),
    };
    if let Err(e) = config::write_private(&key, &private_key)
        .and_then(|_| config::write_public(&dir.join(cert::CERT_FILE), &certificate))
    {
        return fail(&e);
    }
    println!("FINGERPRINT={}", cert::fingerprint(&certificate));
    new_token(dir)
}

/// The settings the service would use, as `key=value` lines the installer reads.
fn config_check(dir: &Path) -> i32 {
    let config = match config::read(dir) {
        Ok(c) => c,
        Err(e) => return fail(&e),
    };
    let allow = match &config.allow {
        config::Allow::Lan => "lan".to_string(),
        config::Allow::Any => "any".to_string(),
        config::Allow::Networks(n) => n.iter().map(|(a, b)| format!("{a}/{b}")).collect::<Vec<_>>().join(","),
    };
    let listen = match config.listen {
        config::Listen::All => "all",
        config::Listen::Loopback => "loopback",
    };
    println!("port={}\nallow={allow}\nlisten={listen}", config.port);
    0
}

#[cfg(unix)]
fn keep_owner_and_mode(path: &Path, pending: &Path) -> std::io::Result<()> {
    use std::os::unix::fs::{MetadataExt, PermissionsExt};
    if let Ok(old) = std::fs::metadata(path) {
        std::os::unix::fs::chown(pending, Some(old.uid()), Some(old.gid()))?;
        std::fs::set_permissions(pending, std::fs::Permissions::from_mode(old.mode() & 0o777))?;
    }
    Ok(())
}

/// On Windows both files have the access list of their directory.
#[cfg(windows)]
fn keep_owner_and_mode(_: &Path, _: &Path) -> std::io::Result<()> {
    Ok(())
}

/// The new hash takes over the old file's owner and mode before it replaces it, so the service can still read it.
fn new_token(dir: &Path) -> i32 {
    let token = match auth::new_token() {
        Ok(t) => t,
        Err(e) => return fail(&e),
    };
    let canonical = auth::canonical(&token).expect("a new token is canonical");
    let digest = auth::digest_hex(&canonical);
    let path = dir.join(auth::TOKEN_FILE);
    let pending = dir.join("token.pending");
    if let Err(e) = config::write_private(&pending, format!("{digest}\n").as_bytes()) {
        return fail(&e);
    }
    let replaced = keep_owner_and_mode(&path, &pending).and_then(|_| std::fs::rename(&pending, &path));
    if replaced.is_err() {
        let _ = std::fs::remove_file(&pending);
        return fail("Cannot replace the stored token. The old one is unchanged.");
    }
    println!("TOKEN={token}");
    0
}
