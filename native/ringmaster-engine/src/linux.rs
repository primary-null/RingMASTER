//! The Linux readings: a fixed list of files under /proc and /sys, read without any privilege. Nothing is run or written.
//!
//! A parser takes the file's text, so each is tested against recorded files. A file that is missing gives no reading.

use crate::metrics::{Reading, Source, counter, gauge};
use std::collections::HashMap;
use std::fs;
use std::io::Read;
use std::path::Path;

const FILE_MAX: u64 = 1024 * 1024;

fn read(path: impl AsRef<Path>) -> Option<String> {
    let mut text = String::new();
    fs::File::open(path).ok()?.take(FILE_MAX).read_to_string(&mut text).ok()?;
    Some(text)
}

fn read_number(path: impl AsRef<Path>) -> Option<f64> {
    read(path)?.trim().parse::<f64>().ok()
}

fn names(dir: &str) -> Vec<String> {
    let mut out: Vec<String> = fs::read_dir(dir).into_iter().flatten().flatten().filter_map(|e| e.file_name().into_string().ok()).collect();
    out.sort();
    out
}

/// /proc/stat, in milliseconds. Time a guest ran is counted by Linux inside `user`, so it is taken out of it.
pub fn stat(text: &str, ticks: f64, out: &mut Vec<Reading>) {
    let ms = 1000.0 / ticks;
    for line in text.lines() {
        let mut fields = line.split_ascii_whitespace();
        let Some(name) = fields.next().and_then(|f| f.strip_prefix("cpu")) else { continue };
        let v: Vec<f64> = fields.map(|f| f.parse().unwrap_or(0.0)).collect();
        if v.len() < 4 {
            continue;
        }
        let at = |i: usize| v.get(i).copied().unwrap_or(0.0);
        let (user, nice, system, irq, steal, guest) = (at(0), at(1), at(2), at(5) + at(6), at(7), at(8) + at(9));
        if name.is_empty() {
            for (metric, value) in [
                ("cpu.user", (user + nice - guest).max(0.0)), ("cpu.system", system), ("cpu.wait", at(4)), ("cpu.irq", irq),
                ("cpu.steal", steal), ("cpu.guest", guest),
            ] {
                out.push(counter(metric, "", value * ms));
            }
        } else if name.bytes().all(|b| b.is_ascii_digit()) {
            out.push(counter("core.busy", name, (user + nice + system + irq + steal) * ms));
        }
    }
}

pub fn meminfo(text: &str, out: &mut Vec<Reading>) {
    let kib: HashMap<&str, f64> = text.lines().filter_map(|l| {
        let (key, rest) = l.split_once(':')?;
        Some((key, rest.split_ascii_whitespace().next()?.parse::<f64>().ok()? * 1024.0))
    }).collect();
    for (metric, key) in [
        ("mem.total", "MemTotal"), ("mem.available", "MemAvailable"), ("mem.free", "MemFree"), ("mem.cached", "Cached"),
        ("swap.total", "SwapTotal"),
    ] {
        if let Some(v) = kib.get(key) {
            out.push(gauge(metric, "", *v));
        }
    }
    if let (Some(total), Some(free)) = (kib.get("SwapTotal"), kib.get("SwapFree")) {
        out.push(gauge("swap.used", "", total - free));
    }
}

pub fn loadavg(text: &str, out: &mut Vec<Reading>) {
    for (metric, field) in ["load.1", "load.5", "load.15"].into_iter().zip(text.split_ascii_whitespace()) {
        if let Ok(v) = field.parse() {
            out.push(gauge(metric, "", v));
        }
    }
}

/// /proc/pressure/*: the total time stalled, from microseconds to milliseconds.
pub fn pressure(text: &str, some: &'static str, full: &'static str, out: &mut Vec<Reading>) {
    for line in text.lines() {
        let metric = match line.split_ascii_whitespace().next() {
            Some("some") => some,
            Some("full") => full,
            _ => continue,
        };
        if let Some(v) = line.rsplit_once("total=").and_then(|(_, t)| t.trim().parse::<f64>().ok()) {
            out.push(counter(metric, "", v / 1000.0));
        }
    }
}

/// /proc/diskstats for the disks [wanted] accepts. Sectors there are always 512 bytes.
pub fn diskstats(text: &str, wanted: impl Fn(&str) -> bool, out: &mut Vec<Reading>) {
    for line in text.lines() {
        let f: Vec<&str> = line.split_ascii_whitespace().collect();
        if f.len() < 14 || !wanted(f[2]) {
            continue;
        }
        for (metric, at, scale) in [
            ("disk.reads", 3, 1.0), ("disk.read", 5, 512.0), ("disk.read_ms", 6, 1.0), ("disk.writes", 7, 1.0),
            ("disk.write", 9, 512.0), ("disk.write_ms", 10, 1.0), ("disk.busy_ms", 12, 1.0),
        ] {
            if let Ok(v) = f[at].parse::<f64>() {
                out.push(counter(metric, f[2], v * scale));
            }
        }
    }
}

pub fn netdev(text: &str, wanted: impl Fn(&str) -> bool, out: &mut Vec<Reading>) {
    for line in text.lines() {
        let Some((name, rest)) = line.split_once(':') else { continue };
        let name = name.trim();
        let v: Vec<f64> = rest.split_ascii_whitespace().filter_map(|f| f.parse().ok()).collect();
        if v.len() < 12 || !wanted(name) {
            continue;
        }
        for (metric, value) in [
            ("net.in", v[0]), ("net.out", v[8]), ("net.errors", v[2] + v[10]), ("net.drops", v[3] + v[11]),
        ] {
            out.push(counter(metric, name, value));
        }
    }
}

pub fn arcstats(text: &str) -> Option<f64> {
    text.lines().find_map(|l| {
        let mut f = l.split_ascii_whitespace();
        if f.next()? != "size" { None } else { f.nth(1)?.parse().ok() }
    })
}

/// "cpu MHz" lines of /proc/cpuinfo, averaged; used where the kernel has no frequency files.
pub fn cpuinfo_mhz(text: &str) -> Option<f64> {
    average(text.lines().filter(|l| l.starts_with("cpu MHz")).filter_map(|l| l.split_once(':')?.1.trim().parse().ok()))
}

fn average(values: impl Iterator<Item = f64>) -> Option<f64> {
    let (sum, n) = values.fold((0.0, 0u32), |(s, n), v| (s + v, n + 1));
    (n > 0).then(|| sum / n as f64)
}

/// The quick files. A container sees its host's devices in /sys, so it reports only what is its own.
pub struct Fast {
    ticks: f64,
    container: bool,
}

impl Fast {
    pub fn new() -> Fast {
        let ticks = unsafe { libc::sysconf(libc::_SC_CLK_TCK) };
        Fast { ticks: if ticks > 0 { ticks as f64 } else { 100.0 }, container: crate::facts::kind().0 == "container" }
    }
}

/// A real or virtual disk, not a partition, loop, RAM disk or a layer (device mapper, md) over other disks.
fn is_disk(name: &str) -> bool {
    !name.contains('/') && Path::new("/sys/block").join(name).join("device").exists()
}

fn is_port(name: &str) -> bool {
    !name.contains('/') && Path::new("/sys/class/net").join(name).join("device").exists()
}

impl Source for Fast {
    fn read(&mut self) -> Vec<Reading> {
        let mut out = Vec::with_capacity(128);
        if let Some(t) = read("/proc/stat") {
            stat(&t, self.ticks, &mut out);
        }
        if let Some(t) = read("/proc/meminfo") {
            meminfo(&t, &mut out);
        }
        if let Some(t) = read("/proc/net/dev") {
            let container = self.container;
            netdev(&t, |n| if container { n != "lo" } else { is_port(n) }, &mut out);
        }
        if self.container {
            return out;
        }
        if let Some(t) = read("/proc/loadavg") {
            loadavg(&t, &mut out);
        }
        for (file, some, full) in [
            ("cpu", "wait.cpu.some", "wait.cpu.full"), ("io", "wait.io.some", "wait.io.full"),
            ("memory", "wait.memory.some", "wait.memory.full"),
        ] {
            if let Some(t) = read(format!("/proc/pressure/{file}")) {
                pressure(&t, some, full, &mut out);
            }
        }
        if let Some(t) = read("/proc/diskstats") {
            diskstats(&t, is_disk, &mut out);
        }
        if let Some(v) = read("/proc/spl/kstat/zfs/arcstats").as_deref().and_then(arcstats) {
            out.push(gauge("mem.zfs", "", v));
        }
        out
    }
}

/// Sensors, clock speeds and link speeds. Reading them goes to the hardware, so it has its own thread.
#[derive(Default)]
pub struct Slow {
    /// Operations of each disk behind a drivetemp sensor when it was last read.
    disk_ops: HashMap<String, f64>,
}

impl Slow {
    pub fn read(&mut self) -> Vec<Reading> {
        if crate::facts::kind().0 == "container" {
            return vec![];
        }
        let mut out = Vec::new();
        let cpufreq = names("/sys/devices/system/cpu").into_iter()
            .filter(|n| n.strip_prefix("cpu").is_some_and(|d| !d.is_empty() && d.bytes().all(|b| b.is_ascii_digit())))
            .filter_map(|n| read_number(format!("/sys/devices/system/cpu/{n}/cpufreq/scaling_cur_freq")));
        if let Some(mhz) = average(cpufreq).map(|khz| khz / 1000.0).or_else(|| cpuinfo_mhz(&read("/proc/cpuinfo")?)) {
            out.push(gauge("cpu.mhz", "", mhz));
        }
        for port in names("/sys/class/net").into_iter().filter(|n| is_port(n)) {
            // -1 or an error while the link is down.
            if let Some(mbit) = read_number(format!("/sys/class/net/{port}/speed")).filter(|v| *v > 0.0) {
                out.push(gauge("net.mbit", &port, mbit));
            }
        }
        for chip in names("/sys/class/hwmon") {
            self.sensors(&format!("/sys/class/hwmon/{chip}"), &mut out);
        }
        out
    }

    fn sensors(&mut self, dir: &str, out: &mut Vec<Reading>) {
        let chip = read(format!("{dir}/name")).unwrap_or_default().trim().to_string();
        let device = fs::read_link(format!("{dir}/device")).ok()
            .and_then(|p| p.file_name().map(|n| n.to_string_lossy().into_owned())).unwrap_or_default();
        let mut name = if device.is_empty() || device.starts_with("0000:") { chip.clone() } else { device };
        if chip == "drivetemp" {
            // The sensor of a SATA disk is the disk itself. It is read only after the disk was used, so a sleeping disk
            // is left asleep and its spin-down timer is not reset.
            let Some(disk) = names(&format!("{dir}/device/block")).into_iter().next() else { return };
            let ops = read(format!("/sys/block/{disk}/stat")).map(|t| {
                let f: Vec<f64> = t.split_ascii_whitespace().map(|v| v.parse().unwrap_or(0.0)).collect();
                f.first().unwrap_or(&0.0) + f.get(4).unwrap_or(&0.0)
            }).unwrap_or(0.0);
            if self.disk_ops.insert(disk.clone(), ops) == Some(ops) {
                return;
            }
            name = disk;
        }
        for file in names(dir) {
            let Some(id) = file.strip_suffix("_input") else { continue };
            let (metric, scale) = if id.starts_with("temp") { ("temp", 1000.0) } else if id.starts_with("fan") { ("fan", 1.0) } else { continue };
            let Some(value) = read_number(format!("{dir}/{file}")).map(|v| v / scale) else { continue };
            // An unconnected sensor reads as something impossible.
            if metric == "temp" && !(-40.0..=150.0).contains(&value) {
                continue;
            }
            let label = read(format!("{dir}/{id}_label")).map(|l| l.trim().to_string()).filter(|l| !l.is_empty()).unwrap_or_else(|| id.into());
            let limit = if metric == "temp" { read_number(format!("{dir}/{id}_crit")).map(|v| v / scale).filter(|v| (30.0..=150.0).contains(v)) } else { None };
            out.push(Reading { limit, ..gauge(metric, &format!("{name}/{label}"), value) });
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn value(out: &[Reading], metric: &str, instance: &str) -> f64 {
        out.iter().find(|r| r.metric == metric && r.instance == instance).unwrap_or_else(|| panic!("{metric} {instance}")).value
    }

    #[test]
    fn cpu_time_is_split_and_guests_are_not_counted_twice() {
        let mut out = vec![];
        stat("cpu  1000 50 200 5000 70 5 15 3 400 10\ncpu0 500 25 100 2500 35 2 8 1 200 5\nintr 1\ncpufreq 1 2 3 4\n", 100.0, &mut out);
        assert_eq!(value(&out, "cpu.user", ""), 6400.0);
        assert_eq!(value(&out, "cpu.guest", ""), 4100.0);
        assert_eq!(value(&out, "cpu.wait", ""), 700.0);
        assert_eq!(value(&out, "cpu.irq", ""), 200.0);
        assert_eq!(value(&out, "core.busy", "0"), 6360.0);
        assert_eq!(out.len(), 7);
    }

    #[test]
    fn disks_ports_and_pressure() {
        let mut out = vec![];
        diskstats(" 259 0 nvme0n1 100 5 2048 30 200 6 4096 60 0 80 90 0 0 0 0\n 259 1 nvme0n1p1 1 1 1 1 1 1 1 1 1 1 1\n", |n| n == "nvme0n1", &mut out);
        assert_eq!(out.len(), 7);
        assert_eq!(value(&out, "disk.read", "nvme0n1"), 1_048_576.0);
        assert_eq!(value(&out, "disk.write_ms", "nvme0n1"), 60.0);
        assert_eq!(value(&out, "disk.busy_ms", "nvme0n1"), 80.0);
        netdev("Inter-|\n face |bytes\n  eth0: 10 1 2 3 0 0 0 0 20 1 4 5 0 0 0 0\n    lo: 1 1 0 0 0 0 0 0 1 1 0 0 0 0 0 0\n", |n| n != "lo", &mut out);
        assert_eq!((value(&out, "net.in", "eth0"), value(&out, "net.out", "eth0")), (10.0, 20.0));
        assert_eq!((value(&out, "net.errors", "eth0"), value(&out, "net.drops", "eth0")), (6.0, 8.0));
        pressure("some avg10=0.00 avg60=0.00 avg300=0.00 total=5000\nfull avg10=0.00 avg60=0.00 avg300=0.00 total=2000\n", "wait.io.some", "wait.io.full", &mut out);
        assert_eq!((value(&out, "wait.io.some", ""), value(&out, "wait.io.full", "")), (5.0, 2.0));
    }

    #[test]
    fn memory_load_clock_and_zfs() {
        let mut out = vec![];
        meminfo("MemTotal: 1000 kB\nMemFree: 100 kB\nMemAvailable: 600 kB\nCached: 300 kB\nSwapTotal: 50 kB\nSwapFree: 20 kB\n", &mut out);
        assert_eq!(value(&out, "swap.used", ""), 30.0 * 1024.0);
        loadavg("0.52 1.20 2.00 2/999 12345\n", &mut out);
        assert_eq!(value(&out, "load.15", ""), 2.0);
        assert_eq!(arcstats("13 1 0x01\nname type data\nhits 4 12\nsize 4 987654\n"), Some(987654.0));
        assert_eq!(cpuinfo_mhz("cpu MHz\t\t: 1000.0\nx: 1\ncpu MHz : 3000.0\n"), Some(2000.0));
        assert_eq!(cpuinfo_mhz("BogoMIPS : 48.00\n"), None);
    }

    #[test]
    fn damaged_files_give_no_reading_and_no_panic() {
        let mut out = vec![];
        for t in ["", "cpu", "cpu a b c d", "\0\0", "eth0:", ": 1 2 3", "some total=", "cpu 1 2", "nvme0n1", "size", "size 4"] {
            stat(t, 100.0, &mut vec![]);
            meminfo(t, &mut out);
            loadavg(t, &mut vec![]);
            pressure(t, "a", "b", &mut out);
            diskstats(t, |_| true, &mut out);
            netdev(t, |_| true, &mut out);
            let _ = (arcstats(t), cpuinfo_mhz(t));
        }
        assert!(out.is_empty());
    }

    #[test]
    fn this_system_gives_cpu_and_memory() {
        let out = Fast::new().read();
        assert!(value(&out, "mem.total", "") > 0.0);
        assert!(value(&out, "core.busy", "0") > 0.0);
        let _ = Slow::default().read();
    }
}
