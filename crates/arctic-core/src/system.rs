//! Facts about the machine the launcher runs on.

use crate::settings::MIN_MEMORY_MB;

#[cfg(windows)]
pub(crate) mod windows;

/// Upper bound for the recommended game memory. More rarely helps and
/// makes garbage collection pauses longer.
const MAX_RECOMMENDED_MB: u32 = 8 * 1024;
/// Memory kept for the OS and other programs when recommending.
const FLOOR_RECOMMENDED_MB: u32 = 2 * 1024;

/// Memory the game is given at most, whatever the setting: what's installed minus room for the
/// system. A setting above what the computer has makes Java fail before the game opens
/// ("Native memory allocation failed").
/// Big modpacks need more than a quarter of the RAM to load a world (Cobbleverse, 300 mods, runs
/// out at 4 GB): (mods in the folder, at least this much memory). Only ever raises the setting.
const PACK_MEMORY: [(usize, u32); 3] = [(250, 8192), (150, 6144), (80, 5120)];

/// The memory for a game with `mods` mods when the player hasn't set one for its instance: the
/// global setting, or more for a big pack (then capped by what the computer can spare).
pub fn memory_for_mods(setting: u32, mods: usize) -> u32 {
    PACK_MEMORY
        .iter()
        .find(|(at_least, _)| mods >= *at_least)
        .map_or(setting, |(_, mb)| setting.max(*mb))
}

/// A PC with this much installed memory or less is a low-end one for the game's memory (what a
/// "4 GB" PC reports is a little less).
const LOW_END_TOTAL_MB: u64 = 4 * 1024;

/// The game's memory on a low-end PC (4 GB installed or less) for a player who hasn't chosen one:
/// what the version needs rather than the 2 to 4 GB meant for bigger PCs. A heap that big on such
/// a PC leaves Windows paging (or Linux killing) the game and everything else while it starts;
/// a smaller heap is set up and collected faster. `None` on any other PC.
///
/// 1.12.2 and older (and alpha/beta) run in 1 GB, as Mojang's own launcher gave them; 1.13 to
/// 1.17 (the new world and rendering code) get 1.5 GB; 1.18 and newer (taller worlds) 2 GB.
/// Never more than half of what is installed.
pub fn low_end_memory_mb(total_mb: Option<u64>, game_version: &str) -> Option<u32> {
    let total = total_mb.filter(|&t| t <= LOW_END_TOTAL_MB)?;
    let needs = match release_minor(game_version) {
        Some(minor) if minor <= 12 => 1024,
        Some(minor) if minor <= 17 => 1536,
        Some(_) => 2048,
        // Alpha and beta (a1.2.6, b1.7.3, rd-132211, c0.30, inf-20100618).
        None if game_version.starts_with(['a', 'b', 'c', 'r', 'i']) => 1024,
        // 26.1 and newer, and snapshots: the newest kind.
        None => 2048,
    };
    let half = u32::try_from(total / 2 / 256 * 256).unwrap_or(u32::MAX);
    Some(needs.min(half).max(MIN_MEMORY_MB))
}

/// `12` for "1.12.2", `8` for "1.8.9" or "1.8-pre1"; `None` for anything not "1.<n>".
fn release_minor(game_version: &str) -> Option<u32> {
    game_version
        .strip_prefix("1.")?
        .split(|c: char| !c.is_ascii_digit())
        .next()?
        .parse()
        .ok()
}

/// Memory Windows can still hand out right now (what the other programs and the page file leave) is
/// what the game's heap grows into. Kept free for them to grow while the game runs.
const COMMIT_SPARE_MB: u64 = 1536;

#[cfg(windows)]
fn available_commit_mb() -> Option<u64> {
    imp::available_commit_bytes().map(|b| b / (1024 * 1024))
}

/// Only Windows hands out memory against a limit that other programs use up.
#[cfg(not(windows))]
fn available_commit_mb() -> Option<u64> {
    None
}

/// `asked`, less if the memory Windows can still commit would run out before the heap is full: the game
/// then dies in its first minutes with "Failed to commit memory (1455)".
fn within_headroom(asked: u32, headroom_mb: Option<u64>) -> u32 {
    match headroom_mb {
        Some(free) => {
            let cap = free
                .saturating_sub(COMMIT_SPARE_MB)
                .min(u64::from(u32::MAX)) as u32;
            asked.min(cap.max(MIN_MEMORY_MB))
        }
        None => asked,
    }
}

pub fn playable_memory_mb(asked: u32) -> u32 {
    let asked = within_headroom(asked, available_commit_mb());
    match total_memory_mb() {
        // Windows pages out quietly, so its page file may back the game. Linux with little or no swap
        // (zram, or none) doesn't: it kills the game when memory runs out, so only installed memory counts.
        Some(total) => asked.min(room_mb(
            total,
            if cfg!(windows) {
                commit_limit_mb()
            } else {
                None
            },
        )),
        None => asked,
    }
}

/// The most memory a game can be given on a computer with `total` MB installed and `commit` MB
/// that Windows (or Linux, with swap) can hand out in all: the installed memory less 2 GB for
/// the system, or, when the page file can back it, up to all of the installed memory. Small
/// computers then start big packs as other launchers do (slower, from the page file), and a
/// setting above the installed memory is still brought down.
fn room_mb(total: u64, commit: Option<u64>) -> u32 {
    let keep = u64::from(FLOOR_RECOMMENDED_MB);
    let by_memory = total.saturating_sub(keep);
    let by_commit = commit.map_or(0, |c| c.saturating_sub(keep).min(total));
    (by_memory.max(by_commit).min(u64::from(u32::MAX)) as u32).max(MIN_MEMORY_MB)
}

/// Memory plus page file (swap) in MiB, if it can be read.
fn commit_limit_mb() -> Option<u64> {
    imp::commit_limit_bytes().map(|b| b / (1024 * 1024))
}

/// Installed physical memory in MiB, if it can be read.
pub fn total_memory_mb() -> Option<u64> {
    imp::total_memory_bytes().map(|b| b / (1024 * 1024))
}

/// Physical memory free for programs right now in MiB (Windows: available physical, Linux:
/// MemAvailable, macOS: free plus inactive pages), if it can be read. Not the commit headroom.
pub fn free_memory_mb() -> Option<u64> {
    imp::free_memory_bytes().map(|b| b / (1024 * 1024))
}

/// A sensible `-Xmx` for this machine: a quarter of RAM, between 2 and
/// 8 GiB, rounded down to 512 MiB.
/// This computer's network name, if known (no lookups).
pub fn host_name() -> Option<String> {
    let from_env = ["COMPUTERNAME", "HOSTNAME"]
        .iter()
        .find_map(|k| std::env::var(k).ok());
    from_env
        .or_else(|| std::fs::read_to_string("/etc/hostname").ok())
        .map(|n| n.trim().to_owned())
        .filter(|n| {
            !n.is_empty()
                && n.chars()
                    .all(|c| c.is_ascii_alphanumeric() || c == '-' || c == '.')
        })
}

pub fn recommended_memory_mb(total_mb: Option<u64>) -> u32 {
    let Some(total) = total_mb else {
        return 4 * 1024;
    };
    let quarter = u32::try_from(total / 4).unwrap_or(u32::MAX);
    let clamped = quarter.clamp(FLOOR_RECOMMENDED_MB, MAX_RECOMMENDED_MB);
    (clamped / 512 * 512).max(MIN_MEMORY_MB)
}

/// Whether the RAM slider should warn that the chosen amount leaves little for the system: only
/// above the recommended amount, and only when it is also over half the installed memory.
pub fn memory_leaves_little_for_system(chosen_mb: u32, total_mb: Option<u64>) -> bool {
    let Some(total) = total_mb else {
        return false;
    };
    chosen_mb > recommended_memory_mb(Some(total)) && u64::from(chosen_mb) > total / 2
}

/// Below this much free space on the drive that holds Arctic's files, setup warns and offers
/// another folder (a few versions, Java and some worlds fill it quickly).
pub const LOW_DISK_BYTES: u64 = 10 * 1024 * 1024 * 1024;

/// Bytes free for this user on the drive holding `path` (or its nearest existing parent), if it
/// can be read.
pub fn free_disk_bytes(path: &std::path::Path) -> Option<u64> {
    let existing = path.ancestors().find(|p| p.exists())?;
    disk_free_at(existing)
}

#[cfg(windows)]
fn disk_free_at(path: &std::path::Path) -> Option<u64> {
    use std::os::windows::ffi::OsStrExt;
    use windows_sys::Win32::Storage::FileSystem::GetDiskFreeSpaceExW;
    let wide: Vec<u16> = path
        .as_os_str()
        .encode_wide()
        .chain(std::iter::once(0))
        .collect();
    let mut available = 0u64;
    // SAFETY: `wide` is NUL-terminated and `available` is a valid out-pointer; the other two
    // outputs are optional and left null.
    let ok = unsafe {
        GetDiskFreeSpaceExW(
            wide.as_ptr(),
            &mut available,
            std::ptr::null_mut(),
            std::ptr::null_mut(),
        )
    };
    (ok != 0).then_some(available)
}

/// `df -Pk`: the POSIX output is the same on Linux and macOS.
#[cfg(not(windows))]
fn disk_free_at(path: &std::path::Path) -> Option<u64> {
    let out = std::process::Command::new("df")
        .arg("-Pk")
        .arg(path)
        .output()
        .ok()?;
    parse_df_available(&String::from_utf8_lossy(&out.stdout))
}

/// The "Available" column (1K blocks) of `df -Pk`'s data line → bytes.
#[cfg_attr(windows, allow(dead_code))]
fn parse_df_available(text: &str) -> Option<u64> {
    let line = text.lines().nth(1)?;
    let kb: u64 = line.split_whitespace().nth(3)?.parse().ok()?;
    Some(kb * 1024)
}

/// "13:05:09" on this computer's clock for a Unix time in milliseconds.
pub fn local_clock(unix_ms: i64) -> Option<String> {
    let secs = imp::local_secs_of_day(unix_ms)?;
    Some(format!(
        "{:02}:{:02}:{:02}",
        secs / 3600,
        secs % 3600 / 60,
        secs % 60
    ))
}

#[cfg(windows)]
mod imp {
    use windows_sys::Win32::Foundation::{FILETIME, SYSTEMTIME};
    use windows_sys::Win32::System::SystemInformation::{GlobalMemoryStatusEx, MEMORYSTATUSEX};
    use windows_sys::Win32::System::Time::{FileTimeToSystemTime, SystemTimeToTzSpecificLocalTime};

    /// Seconds since local midnight, with the time zone Windows has set.
    pub fn local_secs_of_day(unix_ms: i64) -> Option<i64> {
        // FILETIME counts 100 ns ticks from 1601.
        let ticks = u64::try_from(
            unix_ms
                .checked_mul(10_000)?
                .checked_add(116_444_736_000_000_000)?,
        )
        .ok()?;
        let file = FILETIME {
            dwLowDateTime: ticks as u32,
            dwHighDateTime: (ticks >> 32) as u32,
        };
        // SAFETY: SYSTEMTIME is plain data, filled in by the calls below.
        let mut utc: SYSTEMTIME = unsafe { std::mem::zeroed() };
        let mut local: SYSTEMTIME = unsafe { std::mem::zeroed() };
        // SAFETY: all pointers are to live, initialized values; a null zone means the current one.
        let ok = unsafe {
            FileTimeToSystemTime(&file, &mut utc) != 0
                && SystemTimeToTzSpecificLocalTime(std::ptr::null(), &utc, &mut local) != 0
        };
        ok.then(|| {
            i64::from(local.wHour) * 3600 + i64::from(local.wMinute) * 60 + i64::from(local.wSecond)
        })
    }

    pub fn total_memory_bytes() -> Option<u64> {
        // SAFETY: MEMORYSTATUSEX is plain data; dwLength must be set before the call.
        let mut status: MEMORYSTATUSEX = unsafe { std::mem::zeroed() };
        status.dwLength = std::mem::size_of::<MEMORYSTATUSEX>() as u32;
        // SAFETY: `status` is a valid, initialized MEMORYSTATUSEX.
        let ok = unsafe { GlobalMemoryStatusEx(&mut status) };
        (ok != 0).then_some(status.ullTotalPhys)
    }

    /// Physical memory that is available right now (not the commit headroom).
    pub fn free_memory_bytes() -> Option<u64> {
        // SAFETY: as above.
        let mut status: MEMORYSTATUSEX = unsafe { std::mem::zeroed() };
        status.dwLength = std::mem::size_of::<MEMORYSTATUSEX>() as u32;
        // SAFETY: `status` is a valid, initialized MEMORYSTATUSEX.
        let ok = unsafe { GlobalMemoryStatusEx(&mut status) };
        (ok != 0).then_some(status.ullAvailPhys)
    }

    /// The commit limit: installed memory plus the page file.
    pub fn commit_limit_bytes() -> Option<u64> {
        // SAFETY: as above.
        let mut status: MEMORYSTATUSEX = unsafe { std::mem::zeroed() };
        status.dwLength = std::mem::size_of::<MEMORYSTATUSEX>() as u32;
        // SAFETY: `status` is a valid, initialized MEMORYSTATUSEX.
        let ok = unsafe { GlobalMemoryStatusEx(&mut status) };
        (ok != 0).then_some(status.ullTotalPageFile)
    }

    /// What can still be committed now: the commit limit less what everything running has committed.
    pub fn available_commit_bytes() -> Option<u64> {
        // SAFETY: as above.
        let mut status: MEMORYSTATUSEX = unsafe { std::mem::zeroed() };
        status.dwLength = std::mem::size_of::<MEMORYSTATUSEX>() as u32;
        // SAFETY: `status` is a valid, initialized MEMORYSTATUSEX.
        let ok = unsafe { GlobalMemoryStatusEx(&mut status) };
        (ok != 0).then_some(status.ullAvailPageFile)
    }
}

#[cfg(target_os = "macos")]
mod imp {
    /// Seconds since local midnight. The zone's offset comes from `date`,
    /// asked once (a daylight-saving change mid-session is off by an hour).
    pub fn local_secs_of_day(unix_ms: i64) -> Option<i64> {
        static OFFSET: std::sync::OnceLock<Option<i64>> = std::sync::OnceLock::new();
        let offset = (*OFFSET.get_or_init(|| {
            let out = std::process::Command::new("date")
                .arg("+%z")
                .output()
                .ok()?;
            super::parse_utc_offset(String::from_utf8_lossy(&out.stdout).trim())
        }))?;
        Some((unix_ms / 1000 + offset).rem_euclid(86_400))
    }
    /// `sysctl -n hw.memsize`: the installed memory in bytes.
    pub fn total_memory_bytes() -> Option<u64> {
        let out = std::process::Command::new("/usr/sbin/sysctl")
            .args(["-n", "hw.memsize"])
            .output()
            .ok()?;
        String::from_utf8_lossy(&out.stdout).trim().parse().ok()
    }

    unsafe extern "C" {
        fn mach_host_self() -> u32;
        fn host_page_size(host: u32, size: *mut usize) -> i32;
        fn host_statistics64(host: u32, flavor: i32, info: *mut u32, count: *mut u32) -> i32;
    }

    /// Free plus inactive pages from `host_statistics64` (HOST_VM_INFO64), in bytes.
    pub fn free_memory_bytes() -> Option<u64> {
        const HOST_VM_INFO64: i32 = 4;
        // vm_statistics64 is 38 words; its first fields are free_count, active_count, inactive_count.
        const WORDS: u32 = 38;
        let mut info = [0u32; 40];
        let mut count = WORDS;
        let mut page = 0usize;
        // SAFETY: `info` holds at least `count` words, `page` and `count` are valid out-pointers,
        // and the host port comes from mach_host_self.
        let ok = unsafe {
            let host = mach_host_self();
            host_page_size(host, &mut page) == 0
                && host_statistics64(host, HOST_VM_INFO64, info.as_mut_ptr(), &mut count) == 0
        };
        (ok && page > 0).then(|| (u64::from(info[0]) + u64::from(info[2])) * page as u64)
    }

    /// macOS grows its swap as needed: no fixed limit to go by.
    pub fn commit_limit_bytes() -> Option<u64> {
        None
    }
}

#[cfg(not(any(windows, target_os = "macos")))]
mod imp {
    /// Seconds since local midnight. The zone's offset comes from `date`,
    /// asked once (a daylight-saving change mid-session is off by an hour).
    pub fn local_secs_of_day(unix_ms: i64) -> Option<i64> {
        static OFFSET: std::sync::OnceLock<Option<i64>> = std::sync::OnceLock::new();
        let offset = (*OFFSET.get_or_init(|| {
            let out = std::process::Command::new("date")
                .arg("+%z")
                .output()
                .ok()?;
            super::parse_utc_offset(String::from_utf8_lossy(&out.stdout).trim())
        }))?;
        Some((unix_ms / 1000 + offset).rem_euclid(86_400))
    }
    pub fn total_memory_bytes() -> Option<u64> {
        let text = std::fs::read_to_string("/proc/meminfo").ok()?;
        super::parse_meminfo(&text)
    }

    /// MemAvailable: what can be given to programs without swapping.
    pub fn free_memory_bytes() -> Option<u64> {
        let text = std::fs::read_to_string("/proc/meminfo").ok()?;
        super::meminfo_field(&text, "MemAvailable:")
    }

    /// Memory plus swap.
    pub fn commit_limit_bytes() -> Option<u64> {
        let text = std::fs::read_to_string("/proc/meminfo").ok()?;
        let swap = super::meminfo_field(&text, "SwapTotal:")?;
        Some(super::parse_meminfo(&text)? + swap)
    }
}

/// `+0300` / `-0530` → seconds east of UTC.
#[cfg_attr(windows, allow(dead_code))]
fn parse_utc_offset(text: &str) -> Option<i64> {
    let sign = match text.chars().next()? {
        '+' => 1,
        '-' => -1,
        _ => return None,
    };
    let digits = text.get(1..5)?;
    let hours: i64 = digits.get(..2)?.parse().ok()?;
    let minutes: i64 = digits.get(2..)?.parse().ok()?;
    Some(sign * (hours * 3600 + minutes * 60))
}

/// `MemTotal:  16318376 kB` → bytes.
#[cfg_attr(any(windows, target_os = "macos"), allow(dead_code))]
fn parse_meminfo(text: &str) -> Option<u64> {
    meminfo_field(text, "MemTotal:")
}

/// A `/proc/meminfo` field (in kB there) → bytes.
#[cfg_attr(any(windows, target_os = "macos"), allow(dead_code))]
fn meminfo_field(text: &str, name: &str) -> Option<u64> {
    let line = text.lines().find(|l| l.starts_with(name))?;
    let kb: u64 = line.split_whitespace().nth(1)?.parse().ok()?;
    Some(kb * 1024)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn df_available_column_is_read_in_bytes() {
        let out = "Filesystem     1024-blocks      Used Available Capacity Mounted on\n\
                   /dev/sda1        102400000  95000000   7340032      93% /\n";
        assert_eq!(parse_df_available(out), Some(7_340_032 * 1024));
        assert_eq!(parse_df_available(""), None);
    }

    #[test]
    fn ram_warning_never_shows_at_or_below_the_recommended_amount() {
        // 4 GB PC (3966 MB usable): recommended is 2.0 GB, which is over half of 3966.
        let total = Some(3966);
        assert_eq!(recommended_memory_mb(total), 2048);
        assert!(!memory_leaves_little_for_system(1024, total));
        assert!(!memory_leaves_little_for_system(2048, total));
        assert!(memory_leaves_little_for_system(2560, total));
        // Just above recommended but not over half of a roomy PC: no warning.
        assert!(!memory_leaves_little_for_system(4096, Some(16_384)));
        assert!(memory_leaves_little_for_system(8704, Some(16_384)));
        // Unknown total: nothing to compare against.
        assert!(!memory_leaves_little_for_system(8192, None));
    }

    #[test]
    fn a_small_computer_with_a_page_file_can_give_all_its_memory() {
        // 4 GB installed, 2 GB kept for the system without a page file to lean on.
        assert_eq!(room_mb(3966, None), 1918);
        assert_eq!(room_mb(3966, Some(3966)), 1918);
        // With a page file: up to all of the installed memory, not beyond it.
        assert_eq!(room_mb(3966, Some(10_000)), 3966);
        // A roomy computer is unchanged.
        assert_eq!(room_mb(16_384, Some(30_000)), 16_384);
        assert_eq!(room_mb(16_384, None), 14_336);
    }

    #[test]
    fn the_heap_never_asks_for_more_than_windows_can_still_commit() {
        // 3.5 GB asked with 4 GB of commit left: 1.5 GB stays free for the other programs.
        assert_eq!(within_headroom(3584, Some(4096)), 2560);
        // Plenty left, or not readable: as asked.
        assert_eq!(within_headroom(3584, Some(20_000)), 3584);
        assert_eq!(within_headroom(3584, None), 3584);
        // Never below the least a game can run with.
        assert_eq!(within_headroom(3584, Some(500)), MIN_MEMORY_MB.min(3584));
    }

    #[test]
    fn recommendation_is_a_quarter_within_bounds() {
        assert_eq!(recommended_memory_mb(Some(16 * 1024)), 4096);
        assert_eq!(recommended_memory_mb(Some(4 * 1024)), 2048);
        assert_eq!(recommended_memory_mb(Some(64 * 1024)), 8192);
        assert_eq!(recommended_memory_mb(Some(10_000)), 2048);
        assert_eq!(recommended_memory_mb(Some(13_000)), 3072);
        assert_eq!(recommended_memory_mb(None), 4096);
    }

    #[test]
    fn big_packs_get_more_memory_and_nothing_gets_less() {
        assert_eq!(memory_for_mods(4096, 12), 4096);
        assert_eq!(memory_for_mods(4096, 90), 5120);
        assert_eq!(memory_for_mods(4096, 160), 6144);
        assert_eq!(memory_for_mods(4096, 300), 8192);
        // A bigger setting stays.
        assert_eq!(memory_for_mods(12288, 300), 12288);
    }

    #[test]
    fn low_end_pcs_get_what_the_version_needs() {
        // A "4 GB" PC reports a little less.
        let pc = Some(3966);
        assert_eq!(low_end_memory_mb(pc, "1.8.9"), Some(1024));
        assert_eq!(low_end_memory_mb(pc, "1.12.2"), Some(1024));
        assert_eq!(low_end_memory_mb(pc, "b1.7.3"), Some(1024));
        assert_eq!(low_end_memory_mb(pc, "1.13"), Some(1536));
        assert_eq!(low_end_memory_mb(pc, "1.16.5"), Some(1536));
        assert_eq!(low_end_memory_mb(pc, "1.17.1"), Some(1536));
        // Never more than half of what is installed (3966 / 2, in 256 MB steps).
        assert_eq!(low_end_memory_mb(pc, "1.18"), Some(1792));
        assert_eq!(low_end_memory_mb(pc, "1.21.11"), Some(1792));
        assert_eq!(low_end_memory_mb(pc, "26.2"), Some(1792));
        assert_eq!(low_end_memory_mb(pc, "25w14a"), Some(1792));
        assert_eq!(low_end_memory_mb(Some(4096), "26.2"), Some(2048));
        assert_eq!(low_end_memory_mb(Some(2048), "26.2"), Some(1024));
        assert_eq!(low_end_memory_mb(Some(2048), "1.8.9"), Some(1024));
        assert_eq!(low_end_memory_mb(Some(800), "1.8.9"), Some(MIN_MEMORY_MB));
        // Bigger PCs, or memory that can't be read: the setting as it is.
        assert_eq!(low_end_memory_mb(Some(4097), "1.8.9"), None);
        assert_eq!(low_end_memory_mb(Some(16_384), "26.2"), None);
        assert_eq!(low_end_memory_mb(None, "1.8.9"), None);
    }

    #[test]
    fn meminfo_available_parses() {
        let text = "MemTotal:       16318376 kB\nMemFree:  100 kB\nMemAvailable:    4194304 kB\n";
        assert_eq!(meminfo_field(text, "MemAvailable:"), Some(4_194_304 * 1024));
        assert_eq!(meminfo_field("MemTotal: 1 kB\n", "MemAvailable:"), None);
    }

    #[test]
    fn free_memory_is_readable_and_within_total() {
        let free = free_memory_mb().expect("free memory");
        let total = total_memory_mb().expect("total memory");
        assert!(free <= total, "{free} > {total}");
    }

    #[test]
    fn meminfo_parses() {
        let text = "MemTotal:       16318376 kB\nMemFree: 1 kB\n";
        assert_eq!(parse_meminfo(text), Some(16_318_376 * 1024));
        assert_eq!(parse_meminfo("nothing"), None);
    }

    #[test]
    fn utc_offsets_parse() {
        assert_eq!(parse_utc_offset("+0300"), Some(10_800));
        assert_eq!(parse_utc_offset("-0530"), Some(-19_800));
        assert_eq!(parse_utc_offset("UTC"), None);
    }

    #[test]
    fn local_clock_is_a_time_of_day() {
        let clock = local_clock(1_790_000_000_000).unwrap();
        assert_eq!(clock.len(), 8);
        assert_eq!(clock.as_bytes()[2], b':');
    }

    #[test]
    fn total_memory_is_readable_here() {
        assert!(total_memory_mb().is_some_and(|mb| mb > 256));
    }
}
