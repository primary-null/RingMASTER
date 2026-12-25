//! The Windows side: the readings, what this system is, and running as a service.
//!
//! Everything is read through system calls that need no privilege; no program or script is run and nothing is changed.
//! Bluetooth and Wi-Fi radios are not reported here.

use crate::json::{object, string};
use crate::metrics::{Reading, Source, counter, gauge};
use std::path::{Path, PathBuf};
use std::ptr::{null, null_mut};
use std::sync::OnceLock;
use std::sync::atomic::{AtomicIsize, Ordering};
use windows_sys::Win32::Foundation::{CloseHandle, HANDLE, INVALID_HANDLE_VALUE, NO_ERROR};
use windows_sys::Win32::NetworkManagement::IpHelper::{FreeMibTable, GetIfTable2, MIB_IF_ROW2, MIB_IF_TABLE2};
use windows_sys::Win32::Security::{CheckTokenMembership, CreateWellKnownSid, WinBuiltinAdministratorsSid};
use windows_sys::Win32::Storage::FileSystem::{CreateFileW, FILE_SHARE_READ, FILE_SHARE_WRITE, OPEN_EXISTING};
use windows_sys::Win32::System::IO::DeviceIoControl;
use windows_sys::Win32::System::Ioctl::{DISK_PERFORMANCE, IOCTL_DISK_PERFORMANCE};
use windows_sys::Win32::System::ProcessStatus::{GetPerformanceInfo, PERFORMANCE_INFORMATION};
use windows_sys::Win32::System::Registry::{HKEY_LOCAL_MACHINE, RRF_RT_REG_DWORD, RRF_RT_REG_SZ, RegGetValueW};
use windows_sys::Win32::System::Services::{
    RegisterServiceCtrlHandlerW, SERVICE_ACCEPT_SHUTDOWN, SERVICE_ACCEPT_STOP, SERVICE_CONTROL_SHUTDOWN, SERVICE_CONTROL_STOP,
    SERVICE_RUNNING, SERVICE_START_PENDING, SERVICE_STATUS, SERVICE_STOP_PENDING, SERVICE_STOPPED, SERVICE_TABLE_ENTRYW, SERVICE_WIN32_OWN_PROCESS,
    SetServiceStatus, StartServiceCtrlDispatcherW,
};
use windows_sys::Win32::System::SystemInformation::{GlobalMemoryStatusEx, MEMORYSTATUSEX};
use windows_sys::Win32::System::Threading::GetActiveProcessorGroupCount;

const MAX_DISKS: u32 = 64;

fn wide(text: &str) -> Vec<u16> {
    text.encode_utf16().chain([0]).collect()
}

fn from_wide(text: &[u16]) -> String {
    String::from_utf16_lossy(&text[..text.iter().position(|c| *c == 0).unwrap_or(text.len())])
}

// --- Readings ---------------------------------------------------------------------------------------------------------

/// SYSTEM_PROCESSOR_PERFORMANCE_INFORMATION; times in 100 ns. Kernel time includes idle, DPC and interrupt time.
#[repr(C)]
#[derive(Clone, Copy, Default)]
struct CpuTimes {
    idle: i64,
    kernel: i64,
    user: i64,
    dpc: i64,
    interrupt: i64,
    interrupts: u32,
}

const SYSTEM_PROCESSOR_PERFORMANCE: i32 = 8;

#[link(name = "ntdll")]
unsafe extern "system" {
    fn NtQuerySystemInformationEx(class: i32, input: *const u16, input_size: u32, out: *mut CpuTimes, size: u32, returned: *mut u32) -> i32;
}

fn cpus(out: &mut Vec<Reading>) {
    let mut all: Vec<CpuTimes> = Vec::new();
    // A processor group holds at most 64; a large machine has more than one.
    for group in 0..unsafe { GetActiveProcessorGroupCount() } {
        let mut times = [CpuTimes::default(); 64];
        let mut returned = 0;
        let status = unsafe { NtQuerySystemInformationEx(SYSTEM_PROCESSOR_PERFORMANCE, &group, 2, times.as_mut_ptr(), size_of_val(&times) as u32, &mut returned) };
        if status < 0 {
            return;
        }
        all.extend_from_slice(&times[..(returned as usize / size_of::<CpuTimes>()).min(64)]);
    }
    let ms = |ticks: i64| ticks.max(0) as f64 / 10_000.0;
    let sum = |f: fn(&CpuTimes) -> i64| ms(all.iter().map(f).sum());
    if all.is_empty() {
        return;
    }
    out.push(counter("cpu.user", "", sum(|c| c.user)));
    out.push(counter("cpu.system", "", sum(|c| c.kernel - c.idle - c.dpc - c.interrupt)));
    out.push(counter("cpu.irq", "", sum(|c| c.dpc + c.interrupt)));
    for (n, c) in all.iter().enumerate() {
        out.push(counter("core.busy", &n.to_string(), ms(c.kernel - c.idle + c.user)));
    }
}

fn memory(out: &mut Vec<Reading>) {
    let mut m = MEMORYSTATUSEX { dwLength: size_of::<MEMORYSTATUSEX>() as u32, ..unsafe { std::mem::zeroed() } };
    if unsafe { GlobalMemoryStatusEx(&mut m) } != 0 {
        out.push(gauge("mem.total", "", m.ullTotalPhys as f64));
        out.push(gauge("mem.available", "", m.ullAvailPhys as f64));
    }
    let mut p: PERFORMANCE_INFORMATION = unsafe { std::mem::zeroed() };
    if unsafe { GetPerformanceInfo(&mut p, size_of::<PERFORMANCE_INFORMATION>() as u32) } != 0 {
        let page = p.PageSize as f64;
        out.push(gauge("mem.cached", "", p.SystemCache as f64 * page));
        out.push(gauge("commit.used", "", p.CommitTotal as f64 * page));
        out.push(gauge("commit.total", "", p.CommitLimit as f64 * page));
    }
}

/// A device handle, closed however the reading ends.
struct Device(HANDLE);

impl Drop for Device {
    fn drop(&mut self) {
        unsafe { CloseHandle(self.0) };
    }
}

/// The counters of each physical disk. The handle asks for no access at all, so it cannot read or write the disk, and it
/// is closed at once, so a removable disk can still be taken out.
fn disks(out: &mut Vec<Reading>) {
    let mut missing = 0;
    for n in 0..MAX_DISKS {
        let path = wide(&format!("\\\\.\\PhysicalDrive{n}"));
        let handle = unsafe { CreateFileW(path.as_ptr(), 0, FILE_SHARE_READ | FILE_SHARE_WRITE, null(), OPEN_EXISTING, 0, 0) };
        if handle == INVALID_HANDLE_VALUE {
            missing += 1;
            // Numbers have gaps after a disk is removed, but not long ones.
            if missing > 8 {
                return;
            }
            continue;
        }
        let device = Device(handle);
        let mut p: DISK_PERFORMANCE = unsafe { std::mem::zeroed() };
        let mut returned = 0u32;
        let ok = unsafe {
            DeviceIoControl(device.0, IOCTL_DISK_PERFORMANCE, null(), 0, (&raw mut p).cast(), size_of::<DISK_PERFORMANCE>() as u32, &mut returned, null_mut())
        };
        if ok == 0 {
            continue;
        }
        let name = format!("Disk {n}");
        let ms = |ticks: i64| ticks.max(0) as f64 / 10_000.0;
        for (metric, value) in [
            ("disk.reads", p.ReadCount as f64), ("disk.read", p.BytesRead as f64), ("disk.read_ms", ms(p.ReadTime)),
            ("disk.writes", p.WriteCount as f64), ("disk.write", p.BytesWritten as f64), ("disk.write_ms", ms(p.WriteTime)),
            ("disk.busy_ms", ms(p.QueryTime - p.IdleTime)),
        ] {
            out.push(counter(metric, &name, value));
        }
    }
}

/// Network cards, without the filter layers and tunnels Windows lists beside them.
fn ports(out: &mut Vec<Reading>) {
    const UP: i32 = 1;
    let mut table: *mut MIB_IF_TABLE2 = null_mut();
    if unsafe { GetIfTable2(&mut table) } != NO_ERROR || table.is_null() {
        return;
    }
    let rows: &[MIB_IF_ROW2] = unsafe { std::slice::from_raw_parts((*table).Table.as_ptr(), (*table).NumEntries as usize) };
    for r in rows {
        let flags = r.InterfaceAndOperStatusFlags._bitfield;
        let (hardware, filter) = (flags & 1 != 0, flags & 2 != 0);
        if !hardware || filter || r.OperStatus != UP {
            continue;
        }
        let name = from_wide(&r.Alias);
        for (metric, value) in [
            ("net.in", r.InOctets), ("net.out", r.OutOctets), ("net.errors", r.InErrors.wrapping_add(r.OutErrors)),
            ("net.drops", r.InDiscards.wrapping_add(r.OutDiscards)),
        ] {
            out.push(counter(metric, &name, value as f64));
        }
        if r.ReceiveLinkSpeed != u64::MAX && r.ReceiveLinkSpeed > 0 {
            out.push(gauge("net.mbit", &name, r.ReceiveLinkSpeed as f64 / 1e6));
        }
    }
    unsafe { FreeMibTable(table.cast()) };
}

pub struct Fast;

impl Source for Fast {
    fn read(&mut self) -> Vec<Reading> {
        let mut out = Vec::with_capacity(64);
        cpus(&mut out);
        memory(&mut out);
        disks(&mut out);
        ports(&mut out);
        out
    }
}

// --- What this system is ----------------------------------------------------------------------------------------------

fn registry_text(key: &str, name: &str) -> String {
    let mut buf = [0u16; 128];
    let mut size = size_of_val(&buf) as u32;
    let (key, name) = (wide(key), wide(name));
    let status = unsafe { RegGetValueW(HKEY_LOCAL_MACHINE, key.as_ptr(), name.as_ptr(), RRF_RT_REG_SZ, null_mut(), buf.as_mut_ptr().cast(), &mut size) };
    if status != NO_ERROR { String::new() } else { from_wide(&buf).trim().chars().filter(|c| !c.is_control()).take(80).collect() }
}

fn registry_number(key: &str, name: &str) -> Option<u32> {
    let (mut value, mut size) = (0u32, 4u32);
    let (key, name) = (wide(key), wide(name));
    let status = unsafe { RegGetValueW(HKEY_LOCAL_MACHINE, key.as_ptr(), name.as_ptr(), RRF_RT_REG_DWORD, null_mut(), (&raw mut value).cast(), &mut size) };
    (status == NO_ERROR).then_some(value)
}

/// The registry still says "Windows 10" on Windows 11; the build number tells them apart.
fn product(name: &str, build: u32) -> String {
    if build >= 22000 { name.replacen("Windows 10", "Windows 11", 1) } else { name.to_string() }
}

/// True when this process has the rights of the Administrators group: an administrator's full token, or the SYSTEM account.
/// The service's own account has not. When Windows does not say, the answer is yes, so the service refuses to run.
pub fn elevated() -> bool {
    // 68 bytes, the longest a security identifier can be.
    let mut sid = [0u32; 17];
    let mut size = size_of_val(&sid) as u32;
    let mut member = 0;
    unsafe {
        CreateWellKnownSid(WinBuiltinAdministratorsSid, null_mut(), sid.as_mut_ptr().cast(), &mut size) == 0
            || CheckTokenMembership(0, sid.as_mut_ptr().cast(), &mut member) == 0
            || member != 0
    }
}

pub fn whoami(started_unix: u64) -> String {
    const VERSION_KEY: &str = "SOFTWARE\\Microsoft\\Windows NT\\CurrentVersion";
    const BIOS_KEY: &str = "HARDWARE\\DESCRIPTION\\System\\BIOS";
    let build = registry_text(VERSION_KEY, "CurrentBuildNumber");
    let name = product(&registry_text(VERSION_KEY, "ProductName"), build.parse().unwrap_or(0));
    let revision = registry_number(VERSION_KEY, "UBR").map(|u| format!("{build}.{u}")).unwrap_or(build);
    let maker = registry_text(BIOS_KEY, "SystemManufacturer");
    let model = registry_text(BIOS_KEY, "SystemProductName");
    let vm = maker == "QEMU" || ["Virtual", "KVM", "VMware"].iter().any(|v| model.contains(v));
    let host = registry_text("SYSTEM\\CurrentControlSet\\Services\\Tcpip\\Parameters", "Hostname");
    let no = || "false".to_string();
    let sees = object(&[
        ("bluetooth_controllers", "0".into()), ("wireless_interfaces", "0".into()), ("system_bus", no()), ("rfkill", no()),
        ("bluetoothctl", no()), ("iw", no()), ("nmcli", no()),
    ]);
    object(&[
        ("product", string("ringmaster-engine")),
        ("version", string(crate::VERSION)),
        ("api", crate::API.to_string()),
        ("probe_sha256", string(&crate::probe::script_sha256())),
        ("host", string(&host)),
        ("os_id", string("windows")),
        ("os_version", string(&revision)),
        ("os_name", string(&name)),
        ("kind", string(if vm { "vm" } else { "machine" })),
        ("kind_detail", string(&if vm { maker.to_lowercase() } else { String::new() })),
        ("arch", string(std::env::consts::ARCH)),
        // Windows has no user number; the app shows `root` only.
        ("uid", "-1".into()),
        ("root", elevated().to_string()),
        ("sees", sees),
        ("started", started_unix.to_string()),
        ("now", (crate::metrics::now_ms() / 1000).to_string()),
    ])
}

// --- The service ------------------------------------------------------------------------------------------------------

const SERVICE: &str = "ringmaster-engine";
static DIR: OnceLock<PathBuf> = OnceLock::new();
static STATUS: AtomicIsize = AtomicIsize::new(0);

fn report(state: u32, exit: u32) {
    let status = SERVICE_STATUS {
        dwServiceType: SERVICE_WIN32_OWN_PROCESS,
        dwCurrentState: state,
        dwControlsAccepted: if state == SERVICE_RUNNING { SERVICE_ACCEPT_STOP | SERVICE_ACCEPT_SHUTDOWN } else { 0 },
        dwWin32ExitCode: exit,
        dwServiceSpecificExitCode: 0,
        dwCheckPoint: 0,
        dwWaitHint: if state == SERVICE_START_PENDING || state == SERVICE_STOP_PENDING { 10_000 } else { 0 },
    };
    unsafe { SetServiceStatus(STATUS.load(Ordering::SeqCst), &status) };
}

unsafe extern "system" fn control(code: u32) {
    if code == SERVICE_CONTROL_STOP || code == SERVICE_CONTROL_SHUTDOWN {
        report(SERVICE_STOP_PENDING, NO_ERROR);
        // Nothing is open that needs finishing: readings live in memory and every connection is short. The end comes from
        // another thread, a moment later, so this call can answer the service manager first; without that answer Windows
        // tells whoever stopped the service that it failed.
        std::thread::spawn(|| {
            std::thread::sleep(std::time::Duration::from_millis(200));
            report(SERVICE_STOPPED, NO_ERROR);
            std::process::exit(0);
        });
    }
}

unsafe extern "system" fn service_main(_: u32, _: *mut *mut u16) {
    const ERROR_SERVICE_SPECIFIC: u32 = 1064; // ERROR_EXCEPTION_IN_SERVICE
    let handle = unsafe { RegisterServiceCtrlHandlerW(wide(SERVICE).as_ptr(), Some(control)) };
    if handle == 0 {
        return;
    }
    STATUS.store(handle, Ordering::SeqCst);
    report(SERVICE_START_PENDING, NO_ERROR);
    let dir = DIR.get().expect("set before the dispatcher starts");
    // RUNNING is reported only when the port is held, so the installer's start waits for the truth.
    crate::server::serve(dir, false, || report(SERVICE_RUNNING, NO_ERROR));
    report(SERVICE_STOPPED, ERROR_SERVICE_SPECIFIC);
}

/// Runs under the service manager. Started by hand it says so and ends.
pub fn service(dir: &Path) -> i32 {
    let _ = DIR.set(dir.to_path_buf());
    let mut name = wide(SERVICE);
    let table = [
        SERVICE_TABLE_ENTRYW { lpServiceName: name.as_mut_ptr(), lpServiceProc: Some(service_main) },
        SERVICE_TABLE_ENTRYW { lpServiceName: null_mut(), lpServiceProc: None },
    ];
    if unsafe { StartServiceCtrlDispatcherW(table.as_ptr()) } == 0 {
        eprintln!("ringmaster-engine: this command is for the Windows service manager. Use serve to run it by hand.");
        return 1;
    }
    0
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn this_system_gives_cpu_memory_and_a_disk() {
        let out = Fast.read();
        let has = |m: &str| out.iter().any(|r| r.metric == m && r.value > 0.0);
        assert!(has("cpu.user") && has("cpu.system") && has("core.busy") && has("mem.total") && has("commit.used"));
        assert!(has("disk.read"), "a disk answers without administrator rights");
        let cores = out.iter().filter(|r| r.metric == "core.busy").count();
        assert_eq!(cores, unsafe { windows_sys::Win32::System::Threading::GetActiveProcessorCount(0xffff) } as usize);
    }

    #[test]
    fn counters_only_grow() {
        let first = Fast.read();
        std::thread::sleep(std::time::Duration::from_millis(300));
        let second = Fast.read();
        for a in first.iter().filter(|r| r.counter) {
            if let Some(b) = second.iter().find(|b| b.metric == a.metric && b.instance == a.instance) {
                // A disk's busy time can slip back by a fraction of a millisecond; metrics.rs holds it.
                let slack = if a.metric == "disk.busy_ms" { 5.0 } else { 0.0 };
                assert!(b.value + slack >= a.value, "{} {} went from {} to {}", a.metric, a.instance, a.value, b.value);
            }
        }
    }

    #[test]
    fn windows_11_is_named_by_its_build() {
        assert_eq!(product("Windows 10 Pro", 26100), "Windows 11 Pro");
        assert_eq!(product("Windows 10 Pro", 19045), "Windows 10 Pro");
        assert_eq!(product("Windows Server 2025 Standard", 26100), "Windows Server 2025 Standard");
        assert!(whoami(0).contains("\"os_id\":\"windows\""));
    }
}
