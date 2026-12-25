//! Hardware and performance readings, kept in memory only.
//!
//! One thread reads this system's own counters every [STEP] and keeps the rows for up to a day, within a fixed amount of
//! memory. While someone is looking (a request in the last [LIVE_FOR]) it reads every [LIVE_STEP]; those extra readings
//! only replace `latest` and are not kept. A request never causes a reading itself, so it cannot be used to load the
//! system. Sources that can be slow or hang (sensors, clock speeds) are read by a second thread, so a stuck sensor only
//! goes missing.
//!
//! `GET /v1/metrics?since=MS&step=S` answers with counters as the system counts them and gauges as they are; the app makes
//! rates. A request is two numbers: no name, path or command is ever taken from it.

use crate::json::{object, string};
use std::collections::{HashMap, VecDeque};
use std::sync::{Arc, Mutex, MutexGuard};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

pub const STEP: Duration = Duration::from_secs(10);
pub const LIVE_STEP: Duration = Duration::from_secs(2);
const LIVE_FOR: Duration = Duration::from_secs(15);
const DAY_ROWS: usize = 24 * 60 * 6;
/// All kept rows together. A system with very many disks and cores keeps fewer hours, not more memory.
const KEEP_BYTES: usize = 8 * 1024 * 1024;
/// One answer. The app asks again from the last row when `more` is true.
const ANSWER_BYTES: usize = 1024 * 1024;
const MAX_SERIES: usize = 1024;
const MAX_INSTANCE: usize = 80;
/// A slow reading older than this is left out rather than shown as current.
const SLOW_STALE: Duration = Duration::from_secs(35);
pub const STEP_SECONDS: std::ops::RangeInclusive<u64> = 10..=3600;

/// One reading. `metric` is one of the fixed names in the platform readers; `instance` is a core, disk, port or sensor.
#[derive(Clone, Debug, PartialEq)]
pub struct Reading {
    pub metric: &'static str,
    pub instance: String,
    /// It only grows (bytes, operations, milliseconds); the app turns two of them into a rate.
    pub counter: bool,
    pub value: f64,
    /// The hardware's own limit for this reading, such as a sensor's critical temperature.
    pub limit: Option<f64>,
}

pub fn gauge(metric: &'static str, instance: &str, value: f64) -> Reading {
    Reading { metric, instance: instance.into(), counter: false, value, limit: None }
}

pub fn counter(metric: &'static str, instance: &str, value: f64) -> Reading {
    Reading { metric, instance: instance.into(), counter: true, value, limit: None }
}

struct Series {
    metric: &'static str,
    instance: String,
    counter: bool,
    limit: Option<f64>,
    /// The highest value of a counter so far; see [steady].
    top: f64,
}

/// A row's values stand at their series' index; a missing one is NaN. A row made before a series appeared is shorter.
struct Row {
    ms: u64,
    values: Box<[f64]>,
}

struct Kept {
    /// Changes when the rows start again: at a start, or when the clock went backwards.
    run: u64,
    series: Vec<Series>,
    index: HashMap<(&'static str, String), usize>,
    rows: VecDeque<Row>,
    bytes: usize,
    latest: Option<Row>,
    asked: Option<Instant>,
}

impl Kept {
    fn new(run: u64) -> Kept {
        Kept { run, series: vec![], index: HashMap::new(), rows: VecDeque::new(), bytes: 0, latest: None, asked: None }
    }

    fn row(&mut self, ms: u64, readings: Vec<Reading>) -> Row {
        let mut values = vec![f64::NAN; self.series.len()];
        for r in readings {
            if !r.value.is_finite() {
                continue;
            }
            let instance = clean(&r.instance);
            let at = match self.index.get(&(r.metric, instance.clone())) {
                Some(at) => *at,
                None if self.series.len() < MAX_SERIES => {
                    self.index.insert((r.metric, instance.clone()), self.series.len());
                    self.series.push(Series { metric: r.metric, instance, counter: r.counter, limit: r.limit, top: r.value });
                    values.push(f64::NAN);
                    self.series.len() - 1
                }
                None => continue,
            };
            let s = &mut self.series[at];
            values[at] = if s.counter { steady(s.metric, s.top, r.value) } else { r.value };
            s.top = values[at];
        }
        Row { ms, values: values.into_boxed_slice() }
    }

    fn add(&mut self, ms: u64, readings: Vec<Reading>, keep: bool) {
        let newest = self.latest.as_ref().map_or(0, |r| r.ms).max(self.rows.back().map_or(0, |r| r.ms));
        if ms <= newest {
            // The clock was set back. Old rows would sit in the future, so they go, and the app is told by `run`.
            let asked = self.asked;
            *self = Kept::new(self.run.wrapping_add(1));
            self.asked = asked;
        }
        let row = self.row(ms, readings);
        if !keep {
            self.latest = Some(row);
            return;
        }
        self.latest = None;
        self.bytes += size(&row);
        self.rows.push_back(row);
        while self.rows.len() > DAY_ROWS || self.bytes > KEEP_BYTES {
            let Some(old) = self.rows.pop_front() else { break };
            self.bytes -= size(&old);
        }
    }

    /// The rows after [since] at least [step] apart, oldest first, then the latest reading when nothing was left out.
    fn answer(&self, since: u64, step: Duration, limit: usize) -> String {
        let step = step.as_millis() as u64;
        let mut rows = String::new();
        let mut more = false;
        // A coarse answer goes on from `since`, which is the last row of the answer before it.
        let mut last = since;
        let mut first = true;
        let mut thinned = since > 0 && step > STEP.as_millis() as u64;
        let live = self.latest.iter();
        let start = self.rows.partition_point(|r| r.ms <= since);
        let kept = self.rows.range(start..).map(|r| (r, true)).chain(live.map(|r| (r, false)));
        for (row, thin) in kept {
            // Half a second of slack: readings are made about, not exactly, a step apart.
            if row.ms <= since || (thin && thinned && row.ms + 500 < last + step) {
                continue;
            }
            if rows.len() > limit {
                more = true;
                break;
            }
            if !first {
                rows.push(',');
            }
            write_row(&mut rows, row);
            first = false;
            thinned = true;
            last = row.ms;
        }
        let series: Vec<String> = self.series.iter().map(|s| {
            let mut fields = vec![("m", string(s.metric)), ("i", string(&s.instance)), ("c", s.counter.to_string())];
            if let Some(limit) = s.limit {
                fields.push(("limit", number(limit)));
            }
            object(&fields)
        }).collect();
        object(&[
            ("api", crate::API.to_string()),
            ("metrics", "1".into()),
            ("run", string(&format!("{:x}", self.run))),
            ("now", now_ms().to_string()),
            ("step", STEP.as_secs().to_string()),
            ("cores", cores().to_string()),
            ("oldest", self.rows.front().map_or("null".into(), |r| r.ms.to_string())),
            ("more", more.to_string()),
            ("series", format!("[{}]", series.join(","))),
            ("rows", format!("[{rows}]")),
        ])
    }
}

/// Some systems' time counters step back by a hair between two readings (time waiting on Linux, a disk's busy time on
/// Windows). That would look like a restart, so a time counter that drops by less than a second stays where it was.
fn steady(metric: &str, top: f64, value: f64) -> f64 {
    let time = metric.ends_with("_ms") || ["cpu.", "core.", "wait."].iter().any(|p| metric.starts_with(p));
    if time && value < top && top - value < 1000.0 { top } else { value }
}

fn size(row: &Row) -> usize {
    size_of::<Row>() + row.values.len() * size_of::<f64>()
}

/// `[ms,v0,v1,null,...]`
fn write_row(out: &mut String, row: &Row) {
    out.push('[');
    out.push_str(&row.ms.to_string());
    for v in &row.values {
        out.push(',');
        out.push_str(&number(*v));
    }
    out.push(']');
}

/// A JSON number, at most three decimals. Not a number is null.
fn number(v: f64) -> String {
    if !v.is_finite() {
        "null".into()
    } else if v.fract() == 0.0 {
        format!("{v:.0}")
    } else {
        format!("{v:.3}")
    }
}

/// Names come from the system's hardware, some of it chosen by a device: printable, and short.
fn clean(text: &str) -> String {
    text.chars().filter(|c| !c.is_control()).take(MAX_INSTANCE).collect::<String>().trim().to_string()
}

fn cores() -> usize {
    std::thread::available_parallelism().map(|n| n.get()).unwrap_or(1)
}

pub fn now_ms() -> u64 {
    SystemTime::now().duration_since(UNIX_EPOCH).map(|d| d.as_millis() as u64).unwrap_or(0)
}

/// Where the readings come from. The real ones are the platform's; tests give their own.
pub trait Source: Send + 'static {
    fn read(&mut self) -> Vec<Reading>;
}

pub struct Metrics {
    kept: Mutex<Kept>,
    slow: Mutex<Option<(Instant, Vec<Reading>)>>,
}

impl Metrics {
    pub fn new() -> Metrics {
        Metrics { kept: Mutex::new(Kept::new(now_ms())), slow: Mutex::new(None) }
    }

    /// Starts the two reading threads. Without threads the service still answers, with no rows.
    pub fn start(self: &Arc<Self>, mut fast: impl Source, slow: Option<Box<dyn FnMut() -> Vec<Reading> + Send>>) {
        let me = self.clone();
        let _ = std::thread::Builder::new().name("metrics".into()).stack_size(256 * 1024).spawn(move || {
            let mut kept_at: Option<Instant> = None;
            loop {
                let started = Instant::now();
                let keep = kept_at.is_none_or(|t| started.duration_since(t) + Duration::from_millis(200) >= STEP);
                let mut readings = fast.read();
                readings.extend(me.slow_readings(started));
                if keep {
                    kept_at = Some(started);
                }
                me.lock().add(now_ms(), readings, keep);
                me.pause(started);
            }
        });
        let Some(mut slow) = slow else { return };
        let me = self.clone();
        let _ = std::thread::Builder::new().name("sensors".into()).stack_size(256 * 1024).spawn(move || loop {
            let started = Instant::now();
            let readings = slow();
            *me.slow.lock().unwrap_or_else(|e| e.into_inner()) = Some((Instant::now(), readings));
            me.pause(started);
        });
    }

    fn slow_readings(&self, now: Instant) -> Vec<Reading> {
        match &*self.slow.lock().unwrap_or_else(|e| e.into_inner()) {
            Some((at, readings)) if now.saturating_duration_since(*at) < SLOW_STALE => readings.clone(),
            _ => vec![],
        }
    }

    /// Waits for the next reading: a full step, or a short one from the moment someone looks.
    fn pause(&self, started: Instant) {
        loop {
            let passed = started.elapsed();
            let watched = self.lock().asked.is_some_and(|t| t.elapsed() < LIVE_FOR);
            if passed >= STEP || (watched && passed >= LIVE_STEP) {
                return;
            }
            std::thread::sleep(Duration::from_millis(500).min(STEP - passed));
        }
    }

    fn lock(&self) -> MutexGuard<'_, Kept> {
        self.kept.lock().unwrap_or_else(|e| e.into_inner())
    }

    pub fn answer(&self, query: Query) -> String {
        let mut kept = self.lock();
        kept.asked = Some(Instant::now());
        kept.answer(query.since, Duration::from_secs(query.step), ANSWER_BYTES)
    }
}

#[derive(Debug, PartialEq, Clone, Copy)]
pub struct Query {
    pub since: u64,
    pub step: u64,
}

/// `since=MS` and `step=SECONDS`, each at most once and digits only. Anything else is refused.
pub fn parse_query(query: Option<&str>) -> Option<Query> {
    let (mut since, mut step) = (None, None);
    for part in query.into_iter().flat_map(|q| q.split('&')) {
        let (key, value) = part.split_once('=')?;
        if value.is_empty() || value.len() > 16 || !value.bytes().all(|b| b.is_ascii_digit()) {
            return None;
        }
        let slot = match key {
            "since" => &mut since,
            "step" => &mut step,
            _ => return None,
        };
        if slot.replace(value.parse::<u64>().ok()?).is_some() {
            return None;
        }
    }
    let step = step.unwrap_or(STEP.as_secs());
    STEP_SECONDS.contains(&step).then_some(Query { since: since.unwrap_or(0), step })
}

#[cfg(test)]
mod tests {
    use super::*;

    fn cpu(v: f64) -> Vec<Reading> {
        vec![counter("cpu.user", "", v)]
    }

    #[test]
    fn a_query_is_two_numbers_and_nothing_else() {
        assert_eq!(parse_query(None), Some(Query { since: 0, step: 10 }));
        assert_eq!(parse_query(Some("since=1700000000000&step=60")), Some(Query { since: 1_700_000_000_000, step: 60 }));
        for bad in ["", "since", "since=", "since=-1", "since=1&since=2", "step=5", "step=9999", "path=/etc", "since=1%20", "since=99999999999999999"] {
            assert_eq!(parse_query(Some(bad)), None, "{bad}");
        }
    }

    #[test]
    fn rows_after_since_are_answered_oldest_first_with_the_latest_last() {
        let mut k = Kept::new(1);
        k.add(10_000, cpu(1.0), true);
        k.add(20_000, cpu(2.0), true);
        k.add(22_000, vec![counter("cpu.user", "", 2.5), gauge("temp", "k10temp/Tctl", 54.25)], false);
        let a = k.answer(10_000, STEP, 1000);
        assert!(a.contains("\"rows\":[[20000,2],[22000,2.500,54.250]]"), "{a}");
        assert!(a.contains("\"more\":false"));
        k.add(30_000, cpu(3.0), true);
        assert!(k.answer(20_000, STEP, 1000).contains("\"rows\":[[30000,3,null]]"), "the live reading was not kept");
    }

    #[test]
    fn a_long_answer_is_cut_and_says_so_and_a_coarse_one_skips_rows() {
        let mut k = Kept::new(1);
        for n in 1..=60u64 {
            k.add(n * 10_000, cpu(n as f64), true);
        }
        let cut = k.answer(0, STEP, 40);
        assert!(cut.contains("\"more\":true") && cut.contains("[10000,1]") && !cut.contains("[600000,60]"));
        let coarse = k.answer(0, Duration::from_secs(60), 100_000);
        assert!(coarse.contains("\"rows\":[[10000,1],[70000,7],[130000,13]"), "{coarse}");
        assert!(k.answer(70_000, Duration::from_secs(60), 100_000).contains("\"rows\":[[130000,13],"), "the next page keeps the step");
        assert!(k.answer(22_000, STEP, 100_000).contains("\"rows\":[[30000,3],"), "a kept row soon after a live one is not lost");
    }

    #[test]
    fn a_clock_set_back_starts_the_rows_again() {
        let mut k = Kept::new(7);
        k.add(50_000, cpu(1.0), true);
        k.add(20_000, cpu(2.0), true);
        assert_eq!((k.run, k.rows.len()), (8, 1));
    }

    #[test]
    fn memory_rows_series_and_names_are_bounded() {
        let mut k = Kept::new(1);
        let many: Vec<Reading> = (0..MAX_SERIES + 50).map(|n| gauge("temp", &format!("s{n}"), 1.0)).collect();
        for n in 1..2000u64 {
            k.add(n * 10_000, many.clone(), true);
        }
        assert_eq!(k.series.len(), MAX_SERIES);
        assert!(k.bytes <= KEEP_BYTES && k.bytes == k.rows.iter().map(size).sum::<usize>());
        let mut day = Kept::new(1);
        for n in 1..10_000u64 {
            day.add(n * 10_000, cpu(1.0), true);
        }
        assert_eq!(day.rows.len(), DAY_ROWS);
        assert_eq!(clean(&format!("a\n\u{1b}b{}", "x".repeat(200))).chars().count(), MAX_INSTANCE);
    }

    #[test]
    fn a_time_counter_that_slips_back_a_little_is_held_and_a_restart_is_not() {
        assert_eq!(steady("disk.busy_ms", 5000.0, 4999.8), 5000.0);
        assert_eq!(steady("cpu.wait", 5000.0, 12.0), 12.0);
        assert_eq!(steady("net.in", 5000.0, 4999.0), 4999.0);
    }

    struct Fixed;
    impl Source for Fixed {
        fn read(&mut self) -> Vec<Reading> {
            cpu(5.0)
        }
    }

    #[test]
    fn a_stuck_sensor_does_not_stop_the_other_readings() {
        let m = Arc::new(Metrics::new());
        m.start(Fixed, Some(Box::new(|| loop {
            std::thread::sleep(Duration::from_secs(60));
        })));
        let until = Instant::now() + Duration::from_secs(5);
        while !m.answer(Query { since: 0, step: 10 }).contains("cpu.user") {
            assert!(Instant::now() < until, "no reading");
            std::thread::sleep(Duration::from_millis(20));
        }
    }
}
