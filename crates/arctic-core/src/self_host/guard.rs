//! Keeps a server's process in its place: how much CPU it may take, and that nothing of it is left
//! once it (or the launcher) ends.
//!
//! - **Windows:** a priority class, and a job object with a CPU rate limit that ends every process
//!   in it when the launcher's handle goes, however the launcher goes.
//! - **Linux:** a nice value, a share of the CPU cores, a process group of its own, and SIGTERM (on
//!   which Minecraft saves and stops) when the launcher dies.
//! - **macOS:** a nice value and a process group; Java is told how many cores to plan for.

use std::process::{Child, Command};
use std::time::{Duration, Instant};

use super::config::CpuPriority;

/// What a process has used: CPU time since it started, and memory now.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Usage {
    pub cpu: Duration,
    pub memory_bytes: u64,
}

/// How many of `cores` a share of the CPU comes to: rounded up, never none.
pub(super) fn cores_for(percent: u8, cores: usize) -> usize {
    (cores * usize::from(percent.min(100)))
        .div_ceil(100)
        .clamp(1, cores.max(1))
}

pub(super) fn cores() -> usize {
    std::thread::available_parallelism().map_or(1, usize::from)
}

/// CPU use between two samples as a share of the whole CPU.
#[derive(Default)]
pub(super) struct Meter(Option<(Instant, Duration)>);

impl Meter {
    pub fn percent(&mut self, now: Instant, cpu: Duration, cores: usize) -> f32 {
        let before = self.0.replace((now, cpu));
        let Some((at, was)) = before else { return 0.0 };
        let wall = now.saturating_duration_since(at).as_secs_f32();
        if wall <= 0.0 {
            return 0.0;
        }
        let used = cpu.saturating_sub(was).as_secs_f32();
        (used / wall / cores.max(1) as f32 * 100.0).clamp(0.0, 100.0)
    }
}

pub(super) use imp::{Guard, configure};

#[cfg(windows)]
mod imp {
    use super::{Child, Command, CpuPriority, Duration, Usage};
    use std::os::windows::io::AsRawHandle;
    use std::os::windows::process::CommandExt;
    use windows_sys::Win32::Foundation::{CloseHandle, FILETIME, HANDLE};
    use windows_sys::Win32::System::JobObjects::{
        AssignProcessToJobObject, CreateJobObjectW, JOB_OBJECT_CPU_RATE_CONTROL_ENABLE,
        JOB_OBJECT_CPU_RATE_CONTROL_HARD_CAP, JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE,
        JOBOBJECT_CPU_RATE_CONTROL_INFORMATION, JOBOBJECT_EXTENDED_LIMIT_INFORMATION,
        JobObjectCpuRateControlInformation, JobObjectExtendedLimitInformation,
        SetInformationJobObject, TerminateJobObject,
    };
    use windows_sys::Win32::System::ProcessStatus::{
        K32GetProcessMemoryInfo, PROCESS_MEMORY_COUNTERS,
    };
    use windows_sys::Win32::System::Threading::{
        BELOW_NORMAL_PRIORITY_CLASS, CREATE_NO_WINDOW, GetProcessTimes, IDLE_PRIORITY_CLASS,
        NORMAL_PRIORITY_CLASS,
    };

    pub fn configure(cmd: &mut Command, priority: CpuPriority, _cpu_percent: u8) {
        let class = match priority {
            CpuPriority::Low => IDLE_PRIORITY_CLASS,
            CpuPriority::BelowNormal => BELOW_NORMAL_PRIORITY_CLASS,
            CpuPriority::Normal => NORMAL_PRIORITY_CLASS,
        };
        cmd.creation_flags(class | CREATE_NO_WINDOW);
    }

    /// The job the server runs in; closing it ends whatever is still in there.
    pub struct Guard(HANDLE);

    // SAFETY: a job handle may be used from any thread; this one is owned and closed once.
    unsafe impl Send for Guard {}

    impl Guard {
        pub fn attach(child: &Child, cpu_percent: u8) -> std::io::Result<Self> {
            // SAFETY: no attributes and no name; the result is checked.
            let job = unsafe { CreateJobObjectW(std::ptr::null(), std::ptr::null()) };
            if job.is_null() {
                return Err(std::io::Error::last_os_error());
            }
            let guard = Self(job);
            let mut limits = JOBOBJECT_EXTENDED_LIMIT_INFORMATION::default();
            limits.BasicLimitInformation.LimitFlags = JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE;
            guard.set(JobObjectExtendedLimitInformation, &limits)?;
            if cpu_percent < 100 {
                let mut rate = JOBOBJECT_CPU_RATE_CONTROL_INFORMATION {
                    ControlFlags: JOB_OBJECT_CPU_RATE_CONTROL_ENABLE
                        | JOB_OBJECT_CPU_RATE_CONTROL_HARD_CAP,
                    ..Default::default()
                };
                // In hundredths of a percent of the whole CPU.
                rate.Anonymous.CpuRate = u32::from(cpu_percent.max(1)) * 100;
                // Not available everywhere (an outer job may forbid it): the priority still helps.
                if let Err(e) = guard.set(JobObjectCpuRateControlInformation, &rate) {
                    log::warn!("local server: no CPU limit: {e}");
                }
            }
            // SAFETY: both handles are open.
            if unsafe { AssignProcessToJobObject(guard.0, child.as_raw_handle()) } == 0 {
                return Err(std::io::Error::last_os_error());
            }
            Ok(guard)
        }

        fn set<T>(&self, class: i32, value: &T) -> std::io::Result<()> {
            // SAFETY: `value` is the structure `class` takes, with its own size.
            let ok = unsafe {
                SetInformationJobObject(
                    self.0,
                    class,
                    std::ptr::from_ref(value).cast(),
                    std::mem::size_of::<T>() as u32,
                )
            };
            if ok == 0 {
                Err(std::io::Error::last_os_error())
            } else {
                Ok(())
            }
        }

        /// Windows has no polite request to end a program without a window.
        pub fn ask_to_end(&self) -> bool {
            false
        }

        pub fn kill(&self) {
            // SAFETY: the job is open.
            unsafe { TerminateJobObject(self.0, 1) };
        }

        pub fn usage(&self, child: &Child) -> Option<Usage> {
            let process: HANDLE = child.as_raw_handle();
            let zero = FILETIME::default();
            let (mut created, mut ended, mut kernel, mut user) = (zero, zero, zero, zero);
            let mut memory = PROCESS_MEMORY_COUNTERS {
                cb: std::mem::size_of::<PROCESS_MEMORY_COUNTERS>() as u32,
                ..Default::default()
            };
            // SAFETY: the child's handle is open and every output is valid.
            let ok = unsafe {
                GetProcessTimes(process, &mut created, &mut ended, &mut kernel, &mut user) != 0
                    && K32GetProcessMemoryInfo(process, &mut memory, memory.cb) != 0
            };
            // In steps of 100 ns.
            let ticks =
                |t: FILETIME| (u64::from(t.dwHighDateTime) << 32) | u64::from(t.dwLowDateTime);
            ok.then(|| Usage {
                cpu: Duration::from_nanos((ticks(kernel) + ticks(user)).saturating_mul(100)),
                memory_bytes: memory.WorkingSetSize as u64,
            })
        }
    }

    impl Drop for Guard {
        fn drop(&mut self) {
            // SAFETY: owned, and closed only here.
            unsafe { CloseHandle(self.0) };
        }
    }
}

#[cfg(unix)]
mod imp {
    use super::{Child, Command, CpuPriority, Usage};
    use std::os::unix::process::CommandExt;

    /// The calling thread has to live as long as the process: on Linux the process is asked to end
    /// when the thread that started it does.
    pub fn configure(cmd: &mut Command, priority: CpuPriority, cpu_percent: u8) {
        let nice = match priority {
            CpuPriority::Low => 19,
            CpuPriority::BelowNormal => 10,
            CpuPriority::Normal => 0,
        };
        #[cfg(target_os = "linux")]
        let cores = share_of_cores(cpu_percent);
        #[cfg(not(target_os = "linux"))]
        let _ = cpu_percent;
        cmd.process_group(0);
        // SAFETY: only async-signal-safe system calls, on values made before the fork.
        unsafe {
            cmd.pre_exec(move || {
                if nice > 0 {
                    libc::setpriority(libc::PRIO_PROCESS, 0, nice);
                }
                #[cfg(target_os = "linux")]
                {
                    libc::prctl(libc::PR_SET_PDEATHSIG, libc::SIGTERM as libc::c_ulong);
                    if let Some(cores) = &cores {
                        libc::sched_setaffinity(0, std::mem::size_of_val(cores), cores);
                    }
                }
                // None of these is worth refusing to start over.
                Ok(())
            });
        }
    }

    /// The last cores this process may use, as many as the limit allows (`None`: all of them).
    #[cfg(target_os = "linux")]
    fn share_of_cores(percent: u8) -> Option<libc::cpu_set_t> {
        // SAFETY: a zeroed set is an empty one; the calls get its real size.
        unsafe {
            let mut all: libc::cpu_set_t = std::mem::zeroed();
            if libc::sched_getaffinity(0, std::mem::size_of_val(&all), &mut all) != 0 {
                return None;
            }
            let count = libc::CPU_COUNT(&all) as usize;
            let mut left = super::cores_for(percent, count);
            if left >= count {
                return None;
            }
            let mut some: libc::cpu_set_t = std::mem::zeroed();
            for cpu in (0..libc::CPU_SETSIZE as usize).rev() {
                if left > 0 && libc::CPU_ISSET(cpu, &all) {
                    libc::CPU_SET(cpu, &mut some);
                    left -= 1;
                }
            }
            Some(some)
        }
    }

    /// The server's process group; dropping it ends whatever is still in there.
    pub struct Guard(libc::pid_t);

    impl Guard {
        pub fn attach(child: &Child, _cpu_percent: u8) -> std::io::Result<Self> {
            libc::pid_t::try_from(child.id())
                .map(Self)
                .map_err(std::io::Error::other)
        }

        fn signal(&self, signal: libc::c_int) {
            // SAFETY: a plain system call. The group is ours: its id can't be given out again while
            // the process is not waited for, and `Drop` runs right after that.
            unsafe { libc::kill(-self.0, signal) };
        }

        /// SIGTERM: the server saves and stops by itself. Returns whether there is such a request.
        pub fn ask_to_end(&self) -> bool {
            self.signal(libc::SIGTERM);
            true
        }

        pub fn kill(&self) {
            self.signal(libc::SIGKILL);
        }

        #[cfg(target_os = "linux")]
        pub fn usage(&self, _child: &Child) -> Option<Usage> {
            let read = |file| std::fs::read_to_string(format!("/proc/{}/{file}", self.0)).ok();
            // SAFETY: plain queries.
            let (tick, page) = unsafe {
                (
                    libc::sysconf(libc::_SC_CLK_TCK),
                    libc::sysconf(libc::_SC_PAGESIZE),
                )
            };
            super::parse_proc(
                &read("stat")?,
                &read("statm")?,
                u64::try_from(tick).ok()?,
                u64::try_from(page).ok()?,
            )
        }

        #[cfg(not(target_os = "linux"))]
        pub fn usage(&self, _child: &Child) -> Option<Usage> {
            let out = Command::new("ps")
                .args(["-o", "rss=,time=", "-p", &self.0.to_string()])
                .output()
                .ok()?;
            super::parse_ps(&String::from_utf8_lossy(&out.stdout))
        }
    }

    impl Drop for Guard {
        fn drop(&mut self) {
            self.kill();
        }
    }
}

/// `/proc/<pid>/stat` (CPU time in ticks) and `statm` (memory in pages).
#[cfg(any(target_os = "linux", test))]
fn parse_proc(stat: &str, statm: &str, tick: u64, page: u64) -> Option<Usage> {
    // The program's name may hold blanks and brackets: count from after the last one.
    let mut fields = stat.rsplit_once(')')?.1.split_whitespace().skip(11);
    let user: u64 = fields.next()?.parse().ok()?;
    let system: u64 = fields.next()?.parse().ok()?;
    let resident: u64 = statm.split_whitespace().nth(1)?.parse().ok()?;
    let millis = user.checked_add(system)?.checked_mul(1000)?;
    Some(Usage {
        cpu: Duration::from_millis(millis.checked_div(tick)?),
        memory_bytes: resident.checked_mul(page)?,
    })
}

/// `ps -o rss=,time=`: kilobytes, then `[[days-]hours:]minutes:seconds[.hundredths]`.
#[cfg(any(all(unix, not(target_os = "linux")), test))]
fn parse_ps(out: &str) -> Option<Usage> {
    let mut fields = out.split_whitespace();
    let kilobytes: u64 = fields.next()?.parse().ok()?;
    let time = fields.next()?;
    let (days, clock) = time.split_once('-').unwrap_or(("0", time));
    let mut seconds = 0.0;
    for part in clock.split(':') {
        seconds = seconds * 60.0 + part.replace(',', ".").parse::<f64>().ok()?;
    }
    seconds += days.parse::<f64>().ok()? * 86_400.0;
    Some(Usage {
        cpu: Duration::try_from_secs_f64(seconds).ok()?,
        memory_bytes: kilobytes.checked_mul(1024)?,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_share_of_the_cores_is_never_nothing() {
        assert_eq!(cores_for(10, 4), 1);
        assert_eq!(cores_for(50, 8), 4);
        assert_eq!(cores_for(80, 6), 5);
        assert_eq!(cores_for(100, 6), 6);
        assert_eq!(cores_for(10, 0), 1);
        assert_eq!(cores_for(255, 4), 4);
    }

    #[test]
    fn use_is_a_share_of_the_whole_cpu() {
        let start = Instant::now();
        let s = Duration::from_secs;
        let mut meter = Meter::default();
        assert_eq!(meter.percent(start, s(5), 4), 0.0);
        assert_eq!(meter.percent(start + s(1), s(7), 4), 50.0);
        assert_eq!(meter.percent(start + s(1), s(9), 4), 0.0);
        assert_eq!(meter.percent(start + s(2), s(100), 4), 100.0);
    }

    #[test]
    fn system_reports_are_read() {
        let stat = "42 (java (x) y) S 1 42 42 0 -1 4 1 2 3 4 250 50 0 0 20 0 30 0 1 2 3";
        assert_eq!(
            parse_proc(stat, "900 100 20 1 0 5 0", 100, 4096),
            Some(Usage {
                cpu: Duration::from_secs(3),
                memory_bytes: 409_600
            })
        );
        assert_eq!(parse_proc("junk", "", 100, 4096), None);
        assert_eq!(
            parse_ps(" 2048 1-01:02:03.50\n"),
            Some(Usage {
                cpu: Duration::from_millis(90_123_500),
                memory_bytes: 2048 * 1024
            })
        );
        assert_eq!(parse_ps(""), None);
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn a_guarded_process_is_limited_measured_and_ended_with_its_children() {
        let mut cmd = Command::new("sh");
        cmd.args(["-c", "sleep 60 & echo $!; wait"])
            .stdout(std::process::Stdio::piped());
        configure(&mut cmd, CpuPriority::BelowNormal, 10);
        let mut child = cmd.spawn().unwrap();
        let guard = Guard::attach(&child, 10).unwrap();
        let mut line = String::new();
        std::io::BufRead::read_line(
            &mut std::io::BufReader::new(child.stdout.take().unwrap()),
            &mut line,
        )
        .unwrap();
        let grandchild = line.trim().to_owned();
        assert!(guard.usage(&child).unwrap().memory_bytes > 0);
        let stat = std::fs::read_to_string(format!("/proc/{}/stat", child.id())).unwrap();
        // Field 19: the nice value (only raised here, so it can't be below ours).
        let nice: i32 = stat
            .rsplit_once(')')
            .unwrap()
            .1
            .split_whitespace()
            .nth(16)
            .unwrap()
            .parse()
            .unwrap();
        assert!(nice >= 10, "{nice}");
        let allowed = std::fs::read_to_string(format!("/proc/{}/status", child.id())).unwrap();
        assert!(allowed.contains("Cpus_allowed_list"));

        guard.kill();
        child.wait().unwrap();
        drop(guard);
        let gone = || {
            std::fs::read_to_string(format!("/proc/{grandchild}/stat"))
                .map_or(true, |s| s.contains(") Z"))
        };
        for _ in 0..50 {
            if gone() {
                return;
            }
            std::thread::sleep(Duration::from_millis(20));
        }
        panic!("the grandchild is still running");
    }
}
