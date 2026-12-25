//! The HTTPS service: one request per connection, a thread per connection up to [MAX_CONNECTIONS], and up to
//! [MAX_PER_CALLER] of them for one caller.
//!
//! Endpoints (api 1):
//!   GET  /v1/ping                       no token; says this is an Engine and its api, nothing else
//!   GET  /v1/whoami                     version, host, kind of system, what it can see
//!   GET  /v1/radios                     the probe
//!   GET  /v1/metrics?since=MS&step=S    hardware and performance readings kept in memory; see metrics.rs
//!   POST /v1/scan/bluetooth?seconds=N   a Bluetooth scan, one at a time
//!   POST /v1/scan/wifi?seconds=N        a Wi-Fi scan, one at a time
//! On Windows the radio endpoints answer 501.
//! The token comes in `Authorization: Bearer ...`. A wrong one is answered after [WRONG_TOKEN_DELAY] and counted; a
//! caller with too many wrong ones is answered 429 with `Retry-After` until its lockout ends. The right token always works.

use crate::auth::{self, Lockout};
use crate::config::{self, Allow, Listen};
use crate::http::{self, Refusal, Request};
use crate::json::{object, string};
use crate::metrics::{self, Metrics};
use crate::probe::{self, Mode};
use rustls::pki_types::{CertificateDer, PrivateKeyDer, PrivatePkcs8KeyDer};
use rustls::{ServerConfig, ServerConnection, StreamOwned};
#[cfg(unix)]
use crate::facts::whoami;
#[cfg(windows)]
use crate::windows::whoami;
use std::collections::HashMap;
#[cfg(unix)]
use std::collections::HashSet;
#[cfg(unix)]
use std::fs;
use std::io::{self, Write};
use std::net::{IpAddr, Ipv4Addr, Ipv6Addr, SocketAddr, TcpListener, TcpStream};
#[cfg(unix)]
use std::os::unix::fs::MetadataExt;
use std::path::Path;
use std::sync::{Arc, Mutex, MutexGuard, TryLockError};
use std::time::{Duration, Instant};

const MAX_CONNECTIONS: usize = 16;
/// So one caller, who needs no token to connect, cannot hold every place.
const MAX_PER_CALLER: usize = 4;
/// Anyone in the allowed networks can cause a refusal, so refusals get one line in this time, not one each.
const NOTE_EVERY: Duration = Duration::from_secs(5 * 60);
/// The whole exchange before the answer: handshake and request head.
const REQUEST_DEADLINE: Duration = Duration::from_secs(10);
/// The whole answer, however slowly the caller takes it.
const ANSWER_DEADLINE: Duration = Duration::from_secs(30);
const WRONG_TOKEN_DELAY: Duration = Duration::from_secs(1);

struct Shared {
    tls: Arc<ServerConfig>,
    token_hex: String,
    lockout: Lockout,
    metrics: Arc<Metrics>,
    probe_lock: Mutex<()>,
    scan_lock: Mutex<()>,
    places: Places,
    started_unix: u64,
    outside: Tally,
    refused: Tally,
    lockouts: Tally,
}

#[cfg(unix)]
fn privileged() -> bool {
    unsafe { libc::geteuid() == 0 }
}

#[cfg(windows)]
fn privileged() -> bool {
    crate::windows::elevated()
}

#[cfg(unix)]
fn start_readings(metrics: &Arc<Metrics>) {
    let mut slow = crate::linux::Slow::default();
    metrics.start(crate::linux::Fast::new(), Some(Box::new(move || slow.read())));
}

#[cfg(windows)]
fn start_readings(metrics: &Arc<Metrics>) {
    metrics.start(crate::windows::Fast, None);
}

/// Answers until the process ends. [ready] is called once the port is held.
pub fn serve(dir: &Path, as_root: bool, ready: impl FnOnce()) -> i32 {
    if privileged() && !as_root {
        eprintln!("ringmaster-engine: refusing to run as root or an administrator. The installer runs it as its own account; add --as-root only if you mean it.");
        return 1;
    }
    let shared = match load(dir) {
        Ok(s) => Arc::new(s),
        Err(e) => {
            eprintln!("ringmaster-engine: {e}");
            return 1;
        }
    };
    let config = match config::read(dir) {
        Ok(c) => c,
        Err(e) => {
            eprintln!("ringmaster-engine: {e}");
            return 1;
        }
    };
    let listeners = bind(config.port, config.listen);
    if listeners.is_empty() {
        eprintln!("ringmaster-engine: cannot listen on port {}.", config.port);
        return 1;
    }
    let binding = match config.listen {
        Listen::All => "all addresses",
        Listen::Loopback => "127.0.0.1",
    };
    eprintln!("ringmaster-engine {} (api {}) listening on {binding}, port {}, allowing {}", crate::VERSION, crate::API, config.port, describe(&config.allow));
    start_readings(&shared.metrics);
    ready();
    let allow = Arc::new(config.allow);
    let mut threads = Vec::new();
    for listener in listeners {
        let shared = shared.clone();
        let allow = allow.clone();
        threads.push(std::thread::spawn(move || accept(listener, shared, allow)));
    }
    for t in threads {
        let _ = t.join();
    }
    1
}

fn describe(allow: &Allow) -> String {
    match allow {
        Allow::Lan => "local networks and tailnets".into(),
        Allow::Any => "any address".into(),
        Allow::Networks(n) => n.iter().map(|(a, b)| format!("{a}/{b}")).collect::<Vec<_>>().join(", "),
    }
}

fn load(dir: &Path) -> Result<Shared, String> {
    let cert = std::fs::read(dir.join(crate::cert::CERT_FILE)).map_err(|_| "Cannot read the certificate. Run init first.")?;
    let key = std::fs::read(dir.join(crate::cert::KEY_FILE)).map_err(|_| "Cannot read the key.")?;
    let token_hex = std::fs::read_to_string(dir.join(auth::TOKEN_FILE)).map_err(|_| "Cannot read the token.")?.trim().to_string();
    if token_hex.len() != 64 || !token_hex.bytes().all(|b| b.is_ascii_hexdigit()) {
        return Err("The stored token is damaged. Run new-token.".into());
    }
    let provider = Arc::new(rustls::crypto::ring::default_provider());
    let tls = ServerConfig::builder_with_provider(provider)
        .with_protocol_versions(&[&rustls::version::TLS13, &rustls::version::TLS12])
        .map_err(|_| "TLS setup failed.")?
        .with_no_client_auth()
        .with_single_cert(vec![CertificateDer::from(cert)], PrivateKeyDer::Pkcs8(PrivatePkcs8KeyDer::from(key)))
        .map_err(|_| "The key and certificate do not fit together.")?;
    let started_unix = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).map(|d| d.as_secs()).unwrap_or(0);
    Ok(Shared {
        tls: Arc::new(tls),
        token_hex: token_hex.to_ascii_lowercase(),
        lockout: Lockout::default(),
        metrics: Arc::new(Metrics::new()),
        probe_lock: Mutex::new(()),
        scan_lock: Mutex::new(()),
        places: Places::default(),
        started_unix,
        outside: Tally::default(),
        refused: Tally::default(),
        lockouts: Tally::default(),
    })
}

/// Every address of this system: IPv6 (dual-stack where the system allows it) and IPv4. A changed DHCP address or a
/// tailnet that comes up later is answered without a restart; who may connect is decided per caller by `allow`.
fn bind(port: u16, listen: Listen) -> Vec<TcpListener> {
    if listen == Listen::Loopback {
        return TcpListener::bind((Ipv4Addr::LOCALHOST, port)).into_iter().collect();
    }
    let mut out = Vec::new();
    if let Ok(l) = TcpListener::bind(SocketAddr::new(IpAddr::V6(Ipv6Addr::UNSPECIFIED), port)) {
        out.push(l);
    }
    // Fails with "in use" when the IPv6 socket already takes IPv4 too, which is the usual case.
    if let Ok(l) = TcpListener::bind(SocketAddr::new(IpAddr::V4(Ipv4Addr::UNSPECIFIED), port)) {
        out.push(l);
    }
    out
}

fn accept(listener: TcpListener, shared: Arc<Shared>, allow: Arc<Allow>) {
    for stream in listener.incoming() {
        let Ok(stream) = stream else { continue };
        let Ok(peer) = stream.peer_addr() else { continue };
        let ip = config::plain(peer.ip());
        if !config::allowed(&allow, ip) {
            if let Some(n) = shared.outside.add(Instant::now()) {
                eprintln!("ringmaster-engine: closed {n} connections from outside the allowed networks, the last from {ip}");
            }
            continue;
        }
        let Some(place) = shared.places.take(ip) else {
            refused(&shared, ip, "too many connections");
            continue;
        };
        let shared = shared.clone();
        // A thread that cannot start drops the closure, and the place with it.
        let _ = std::thread::Builder::new().stack_size(256 * 1024).spawn(move || {
            let _place = place;
            handle(stream, ip, &shared);
        });
    }
}

/// The connections under way, by caller. An IPv6 caller counts by its /64, as in the lockout.
#[derive(Clone, Default)]
struct Places(Arc<Mutex<HashMap<IpAddr, usize>>>);

impl Places {
    /// A place for [ip], or None when it holds [MAX_PER_CALLER] already or all are taken.
    fn take(&self, ip: IpAddr) -> Option<Place> {
        let caller = auth::caller_key(ip);
        let mut held = self.0.lock().unwrap_or_else(|e| e.into_inner());
        if held.values().sum::<usize>() >= MAX_CONNECTIONS || held.get(&caller).is_some_and(|n| *n >= MAX_PER_CALLER) {
            return None;
        }
        *held.entry(caller).or_default() += 1;
        Some(Place { places: self.clone(), caller })
    }
}

/// One of the [MAX_CONNECTIONS] places, given back however the connection ends, a panic included.
struct Place {
    places: Places,
    caller: IpAddr,
}

impl Drop for Place {
    fn drop(&mut self) {
        let mut held = self.places.0.lock().unwrap_or_else(|e| e.into_inner());
        if let Some(n) = held.get_mut(&self.caller) {
            *n -= 1;
            if *n == 0 {
                held.remove(&self.caller);
            }
        }
    }
}

/// Counts what is worth one line in [NOTE_EVERY]. The first after a quiet time is told at once.
#[derive(Default)]
struct Tally(Mutex<(u64, Option<Instant>)>);

impl Tally {
    /// Counts one more. When a line is due: how many there were since the last line.
    fn add(&self, now: Instant) -> Option<u64> {
        let mut state = self.0.lock().unwrap_or_else(|e| e.into_inner());
        state.0 += 1;
        if state.1.is_some_and(|told| now.saturating_duration_since(told) < NOTE_EVERY) {
            return None;
        }
        state.1 = Some(now);
        Some(std::mem::take(&mut state.0))
    }
}

fn refused(shared: &Shared, ip: IpAddr, why: &str) {
    if let Some(n) = shared.refused.add(Instant::now()) {
        eprintln!("ringmaster-engine: refused {n} requests, the last from {ip} ({why})");
    }
}

/// The socket under TLS. Each read and write waits only for what is left until [deadline]. It has to be here and not
/// around the TLS stream: one TLS read can be many socket reads, and a slow caller would get the full time for each.
struct DeadlineSocket {
    stream: TcpStream,
    deadline: Instant,
}

impl DeadlineSocket {
    fn left(&self) -> io::Result<Duration> {
        let left = self.deadline.saturating_duration_since(Instant::now());
        if left.is_zero() { Err(io::ErrorKind::TimedOut.into()) } else { Ok(left) }
    }
}

impl io::Read for DeadlineSocket {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        self.stream.set_read_timeout(Some(self.left()?))?;
        self.stream.read(buf)
    }
}

impl io::Write for DeadlineSocket {
    fn write(&mut self, buf: &[u8]) -> io::Result<usize> {
        self.stream.set_write_timeout(Some(self.left()?))?;
        self.stream.write(buf)
    }

    fn flush(&mut self) -> io::Result<()> {
        self.stream.flush()
    }
}

fn handle(stream: TcpStream, ip: IpAddr, shared: &Shared) {
    let started = Instant::now();
    let _ = stream.set_nodelay(true);
    let Ok(conn) = ServerConnection::new(shared.tls.clone()) else { return };
    let deadline = started + REQUEST_DEADLINE;
    let mut tls = StreamOwned::new(conn, DeadlineSocket { stream, deadline });
    let read = http::read_request(&mut tls, deadline);
    // A failed handshake (plain http on this port, a client that does not trust the certificate) ends here unanswered.
    let request = match read {
        Ok(r) => r,
        Err(Refusal::Gone) => return,
        Err(Refusal::Status(code)) => {
            tls.sock.deadline = Instant::now() + ANSWER_DEADLINE;
            answer(&mut tls, code, &[], &error_body("request"));
            refused(shared, ip, &format!("status {code}"));
            return;
        }
    };
    let (status, extra, body) = route(&request, ip, shared);
    tls.sock.deadline = Instant::now() + ANSWER_DEADLINE;
    answer(&mut tls, status, &extra, &body);
    tls.conn.send_close_notify();
    let _ = tls.flush();
    match noted(&request.path, status) {
        Noted::Not => {}
        Noted::Summed => refused(shared, ip, &format!("status {status}")),
        Noted::Line => log(ip, &request.method, &request.path, status, started),
    }
}

#[derive(Debug, PartialEq)]
enum Noted { Not, Summed, Line }

/// What the log says about an answer. A ping needs no token and the app reads metrics every few seconds: neither gets a
/// line. Refusals are summed up. 409 and 501 are answers to the right token, so they are not refusals.
fn noted(path: &str, status: u16) -> Noted {
    match status {
        200 if path == "/v1/ping" || path == "/v1/metrics" => Noted::Not,
        400..=499 if status != 409 => Noted::Summed,
        _ => Noted::Line,
    }
}

/// One line for one request: caller, method, route and status. Never a header, a query or the token.
fn log(ip: IpAddr, method: &str, path: &str, status: u16, started: Instant) {
    let route = if KNOWN.iter().any(|(_, p)| *p == path) { path } else { "(other)" };
    let method = if method == "GET" || method == "POST" || method == "-" { method } else { "(other)" };
    eprintln!("ringmaster-engine: {ip} {method} {route} {status} {}ms", started.elapsed().as_millis());
}

const KNOWN: &[(&str, &str)] = &[
    ("GET", "/v1/ping"),
    ("GET", "/v1/whoami"),
    ("GET", "/v1/radios"),
    ("GET", "/v1/metrics"),
    ("POST", "/v1/scan/bluetooth"),
    ("POST", "/v1/scan/wifi"),
];

type Answer = (u16, Vec<(&'static str, String)>, String);

fn route(r: &Request, ip: IpAddr, shared: &Shared) -> Answer {
    let Some((method, path)) = KNOWN.iter().find(|(_, p)| *p == r.path) else {
        return (404, vec![], error_body("not-found"));
    };
    if *method != r.method {
        return (405, vec![("Allow", method.to_string())], error_body("method"));
    }
    let scan = path.starts_with("/v1/scan/");
    let metrics = *path == "/v1/metrics";
    let Some(wanted) = metrics::parse_query(r.query.as_deref().filter(|_| metrics)) else {
        return (400, vec![], error_body("query"));
    };
    let seconds = match (scan, r.query.as_deref()) {
        (false, _) if metrics => 0,
        (_, None) => probe::SCAN_DEFAULT_SECONDS,
        (true, Some(q)) => match q.strip_prefix("seconds=").and_then(|n| n.parse::<u32>().ok()) {
            Some(n) if probe::SCAN_SECONDS.contains(&n) => n,
            _ => return (400, vec![], error_body("seconds")),
        },
        (false, Some(_)) => return (400, vec![], error_body("query")),
    };
    if *path == "/v1/ping" {
        return (200, vec![], object(&[("product", string("ringmaster-engine")), ("api", crate::API.to_string())]));
    }
    // The right token always works. A lockout counts by address, and others can share one (NAT, an IPv6 /64), so a lock
    // that stopped the right token would let them keep the owner out. 125 random bits need no lock to be safe from guessing.
    if !auth::matches(r.authorization.as_deref(), &shared.token_hex) {
        if let Some(left) = shared.lockout.locked(ip, Instant::now()) {
            return (429, vec![("Retry-After", left.to_string())], error_body("locked"));
        }
        std::thread::sleep(WRONG_TOKEN_DELAY);
        if shared.lockout.failed(ip, Instant::now()) {
            if let Some(n) = shared.lockouts.add(Instant::now()) {
                let more = if n > 1 { format!(" ({n} lockouts since the last line like this)") } else { String::new() };
                eprintln!("ringmaster-engine: {ip} sent a wrong token {} times and is locked out for {} minutes{more}", auth::FAILURES_ALLOWED, auth::LOCKOUT.as_secs() / 60);
            }
            return (429, vec![("Retry-After", auth::LOCKOUT.as_secs().to_string())], error_body("locked"));
        }
        return (401, vec![], error_body("token"));
    }
    shared.lockout.succeeded(ip);
    match *path {
        "/v1/whoami" => (200, vec![], whoami(shared.started_unix)),
        "/v1/metrics" => (200, vec![], shared.metrics.answer(wanted)),
        _ if cfg!(windows) => (501, vec![], error_body("windows")),
        "/v1/radios" => run(&shared.probe_lock, Mode::Probe, 0),
        "/v1/scan/bluetooth" => run(&shared.scan_lock, Mode::BluetoothScan, seconds),
        "/v1/scan/wifi" => run(&shared.scan_lock, Mode::WifiScan, seconds),
        _ => (404, vec![], error_body("not-found")),
    }
}

/// The lock when it is free. A run that panicked left nothing behind that the next one could trip over.
fn hold(lock: &Mutex<()>) -> Option<MutexGuard<'_, ()>> {
    match lock.try_lock() {
        Ok(held) => Some(held),
        Err(TryLockError::Poisoned(left)) => Some(left.into_inner()),
        Err(TryLockError::WouldBlock) => None,
    }
}

/// One run at a time per lock: a second caller is told it is busy, never queued.
fn run(lock: &Mutex<()>, mode: Mode, seconds: u32) -> Answer {
    let Some(_held) = hold(lock) else {
        return (409, vec![("Retry-After", "5".to_string())], error_body("busy"));
    };
    let run = probe::run(mode, seconds);
    let body = object(&[
        ("api", crate::API.to_string()),
        ("mode", string(mode.arg())),
        ("seconds", seconds.to_string()),
        ("exit", run.exit.map(|c| c.to_string()).unwrap_or_else(|| "null".into())),
        ("timed_out", run.timed_out.to_string()),
        ("truncated", run.truncated.to_string()),
        ("ms", run.millis.to_string()),
        ("probe_sha256", string(&probe::script_sha256())),
        ("output", string(&String::from_utf8_lossy(&run.output))),
    ]);
    (200, vec![], body)
}

fn answer(tls: &mut impl Write, status: u16, extra: &[(&str, String)], body: &str) {
    let _ = http::write_response(tls, status, extra, body);
}

fn error_body(code: &str) -> String {
    object(&[("error", string(code))])
}

/// Exit 0 when something accepts a connection on the configured port of this system.
pub fn status(dir: &Path) -> i32 {
    let port = config::read(dir).map(|c| c.port).unwrap_or(config::DEFAULT_PORT);
    for ip in [IpAddr::V4(Ipv4Addr::LOCALHOST), IpAddr::V6(Ipv6Addr::LOCALHOST)] {
        if TcpStream::connect_timeout(&SocketAddr::new(ip, port), Duration::from_secs(2)).is_ok() {
            println!("listening on port {port}");
            return 0;
        }
    }
    println!("not listening on port {port}");
    1
}

/// Check that the service manager's process owns a listener for the installed configuration.
/// This is local readiness, independent of the caller allowlist used for HTTPS requests.
#[cfg(unix)]
pub fn ready(dir: &Path, pid: u32, executable: Option<&Path>) -> i32 {
    let config = match config::read(dir) {
        Ok(config) => config,
        Err(error) => {
            eprintln!("ringmaster-engine: {error}");
            return 1;
        }
    };
    let expected = executable.map(Path::to_path_buf).map(Ok).unwrap_or_else(std::env::current_exe);
    let proc = Path::new("/proc").join(pid.to_string());
    let is_expected = expected.and_then(fs::metadata).ok().is_some_and(|expected| {
        fs::metadata(proc.join("exe")).ok().is_some_and(|running| {
            (running.dev(), running.ino()) == (expected.dev(), expected.ino())
        })
    });
    if is_expected && owns_listener(&proc, config.port, config.listen) {
        println!("ringmaster-engine is listening on port {}", config.port);
        return 0;
    }
    eprintln!("ringmaster-engine: process {pid} does not own the expected Engine listener on port {}.", config.port);
    1
}

#[cfg(unix)]
fn owns_listener(proc: &Path, port: u16, listen: Listen) -> bool {
    let Ok(fds) = fs::read_dir(proc.join("fd")) else { return false };
    let sockets: HashSet<u64> = fds
        .flatten()
        .filter_map(|fd| {
            let target = fs::read_link(fd.path()).ok()?;
            target.to_str()?.strip_prefix("socket:[")?.strip_suffix(']')?.parse().ok()
        })
        .collect();
    if sockets.is_empty() {
        return false;
    }
    let tables: &[(&str, &str)] = match listen {
        Listen::All => &[("tcp", "00000000"), ("tcp6", "00000000000000000000000000000000")],
        #[cfg(target_endian = "little")]
        Listen::Loopback => &[("tcp", "0100007F")],
        #[cfg(target_endian = "big")]
        Listen::Loopback => &[("tcp", "7F000001")],
    };
    tables.iter().any(|(table, address)| {
        let Ok(entries) = fs::read_to_string(proc.join("net").join(table)) else { return false };
        entries.lines().skip(1).any(|line| {
            let mut fields = line.split_ascii_whitespace().skip(1);
            let Some((ip, local_port)) = fields.next().and_then(|value| value.split_once(':')) else { return false };
            ip == *address
                && u16::from_str_radix(local_port, 16).ok() == Some(port)
                && fields.nth(1) == Some("0A")
                && fields.nth(5).and_then(|inode| inode.parse::<u64>().ok()).is_some_and(|inode| sockets.contains(&inode))
        })
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Read;

    #[cfg(unix)]
    #[test]
    fn the_loopback_listener_uses_ipv4_and_proves_socket_ownership() {
        let listeners = bind(0, Listen::Loopback);
        assert_eq!(listeners.len(), 1);
        let address = listeners[0].local_addr().unwrap();
        assert_eq!(address.ip(), IpAddr::V4(Ipv4Addr::LOCALHOST));
        assert!(owns_listener(Path::new("/proc/self"), address.port(), Listen::Loopback));
        assert!(!owns_listener(Path::new("/proc/self"), address.port(), Listen::All));
        drop(listeners);
        assert!(!owns_listener(Path::new("/proc/self"), address.port(), Listen::Loopback));
    }

    #[test]
    fn a_caller_who_sends_a_byte_at_a_time_is_cut_off_at_the_deadline() {
        let listener = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).unwrap();
        let address = listener.local_addr().unwrap();
        let caller = std::thread::spawn(move || {
            let mut s = TcpStream::connect(address).unwrap();
            for _ in 0..100 {
                if s.write_all(b"x").is_err() {
                    break;
                }
                std::thread::sleep(Duration::from_millis(50));
            }
        });
        let started = Instant::now();
        let mut socket = DeadlineSocket { stream: listener.accept().unwrap().0, deadline: started + Duration::from_millis(400) };
        let mut buf = [0u8; 1];
        while socket.read(&mut buf).is_ok() {}
        assert!(started.elapsed() >= Duration::from_millis(350) && started.elapsed() < Duration::from_secs(3));
        assert!(socket.write(b"x").is_err(), "the deadline covers writes too");
        drop(socket);
        caller.join().unwrap();
    }

    #[test]
    fn a_panic_gives_back_its_place_and_its_run_lock() {
        let places = Places::default();
        let lock = Arc::new(Mutex::new(()));
        let (place, inner) = (places.take(IpAddr::V4(Ipv4Addr::LOCALHOST)).unwrap(), lock.clone());
        let ended = std::thread::spawn(move || {
            let _place = place;
            let _held = inner.lock().unwrap();
            panic!("on purpose");
        });
        assert!(ended.join().is_err());
        assert!(places.0.lock().unwrap().is_empty());
        let held = hold(&lock);
        assert!(held.is_some());
        assert!(hold(&lock).is_none(), "a run under way still makes it busy");
    }

    #[test]
    fn one_caller_gets_four_places_and_leaves_the_others_theirs() {
        let places = Places::default();
        let ip = |s: &str| s.parse::<IpAddr>().unwrap();
        let mut held: Vec<Place> = (0..MAX_PER_CALLER).map(|_| places.take(ip("192.0.2.1")).unwrap()).collect();
        assert!(places.take(ip("192.0.2.1")).is_none());
        // One host can hold a whole /64, so it counts as one caller.
        held.extend((1..=MAX_PER_CALLER).map(|n| places.take(ip(&format!("fd00::{n}"))).unwrap()));
        assert!(places.take(ip("fd00::99")).is_none());
        drop(held.remove(0));
        held.push(places.take(ip("192.0.2.1")).expect("a place given back is free again"));
        held.extend((0..8).map(|n| places.take(ip(&format!("192.0.2.{}", 10 + n))).unwrap()));
        assert_eq!(held.len(), MAX_CONNECTIONS);
        assert!(places.take(ip("192.0.2.99")).is_none(), "all places are taken");
        held.clear();
        assert!(places.0.lock().unwrap().is_empty());
    }

    /// The service on a free port of this computer, with its own key and token.
    fn running() -> (SocketAddr, Arc<Shared>) {
        static NEXT: std::sync::atomic::AtomicUsize = std::sync::atomic::AtomicUsize::new(0);
        let n = NEXT.fetch_add(1, std::sync::atomic::Ordering::SeqCst);
        let dir = std::env::temp_dir().join(format!("ringmaster-engine-test-{}-{n}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        let (certificate, key) = crate::cert::generate().unwrap();
        std::fs::write(dir.join(crate::cert::CERT_FILE), certificate).unwrap();
        std::fs::write(dir.join(crate::cert::KEY_FILE), key).unwrap();
        std::fs::write(dir.join(auth::TOKEN_FILE), "0".repeat(64)).unwrap();
        let shared = Arc::new(load(&dir).unwrap());
        std::fs::remove_dir_all(&dir).unwrap();
        let listener = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).unwrap();
        let address = listener.local_addr().unwrap();
        let serving = shared.clone();
        std::thread::spawn(move || accept(listener, serving, Arc::new(Allow::Any)));
        (address, shared)
    }

    /// Whether the service keeps a silent connection open. A refused one is closed at once.
    fn kept(s: &mut TcpStream) -> bool {
        s.set_read_timeout(Some(Duration::from_millis(500))).unwrap();
        matches!(s.read(&mut [0u8; 1]), Err(e) if matches!(e.kind(), io::ErrorKind::WouldBlock | io::ErrorKind::TimedOut))
    }

    #[test]
    fn the_fifth_connection_of_one_address_is_closed_until_another_ends() {
        let (address, shared) = running();
        let mut open: Vec<TcpStream> = (0..MAX_PER_CALLER).map(|_| TcpStream::connect(address).unwrap()).collect();
        assert!(open.iter_mut().all(kept));
        assert!(!kept(&mut TcpStream::connect(address).unwrap()));
        open.pop();
        let end = Instant::now() + Duration::from_secs(5);
        while shared.places.0.lock().unwrap().values().sum::<usize>() >= MAX_PER_CALLER {
            assert!(Instant::now() < end, "the place was not given back");
            std::thread::sleep(Duration::from_millis(10));
        }
        assert!(kept(&mut TcpStream::connect(address).unwrap()));
    }

    #[test]
    fn many_refusals_are_one_line_in_five_minutes() {
        let tally = Tally::default();
        let start = Instant::now();
        assert_eq!(tally.add(start), Some(1), "the first is told at once");
        for s in 1..300 {
            assert_eq!(tally.add(start + Duration::from_secs(s)), None);
        }
        assert_eq!(tally.add(start + NOTE_EVERY), Some(300));
        assert_eq!(tally.add(start + NOTE_EVERY), None);
    }

    #[test]
    fn what_anyone_can_ask_without_a_token_gets_no_line_of_its_own() {
        for path in ["/v1/ping", "/v1/metrics"] {
            assert_eq!(noted(path, 200), Noted::Not);
        }
        for status in [400, 401, 404, 405, 429] {
            assert_eq!(noted("/v1/ping", status), Noted::Summed);
        }
        for (path, status) in [("/v1/whoami", 200), ("/v1/radios", 200), ("/v1/scan/wifi", 409), ("/v1/radios", 501)] {
            assert_eq!(noted(path, status), Noted::Line);
        }
    }
}
