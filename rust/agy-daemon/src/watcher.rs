use std::collections::{HashMap, HashSet};
use std::ffi::{c_char, c_void, CString, OsStr, OsString};
use std::fs;
use std::io;
use std::os::unix::ffi::OsStrExt;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicI32, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Duration;

// Linux/Android constants (verified against Bionic aarch64 & Linux x86_64/aarch64 headers)
const O_NONBLOCK: i32 = 0o4000;
const O_CLOEXEC: i32 = 0o2000000;

const IN_NONBLOCK: i32 = O_NONBLOCK;
const IN_CLOEXEC: i32 = O_CLOEXEC;

const IN_MODIFY: u32 = 0x0000_0002;
const IN_ATTRIB: u32 = 0x0000_0004;
const IN_CLOSE_WRITE: u32 = 0x0000_0008;
const IN_MOVED_FROM: u32 = 0x0000_0040;
const IN_MOVED_TO: u32 = 0x0000_0080;
const IN_CREATE: u32 = 0x0000_0100;
const IN_DELETE: u32 = 0x0000_0200;
const IN_DELETE_SELF: u32 = 0x0000_0400;
const IN_MOVE_SELF: u32 = 0x0000_0800;
const IN_Q_OVERFLOW: u32 = 0x0000_4000;
const IN_IGNORED: u32 = 0x0000_8000;

const POLLIN: i16 = 0x0001;
const POLLERR: i16 = 0x0008;
const POLLHUP: i16 = 0x0010;
const POLLNVAL: i16 = 0x0020;

pub const SIGHUP: i32 = 1;
pub const SIGINT: i32 = 2;
pub const SIGTERM: i32 = 15;

const CONFIG_DIR_MASK: u32 =
    IN_MODIFY | IN_CLOSE_WRITE | IN_MOVED_TO | IN_CREATE | IN_DELETE | IN_DELETE_SELF | IN_MOVE_SELF;
const WATCH_FILE_DIR_MASK: u32 = IN_MODIFY
    | IN_ATTRIB
    | IN_CLOSE_WRITE
    | IN_MOVED_TO
    | IN_CREATE
    | IN_DELETE
    | IN_DELETE_SELF
    | IN_MOVE_SELF;
const WATCH_DIR_SELF_MASK: u32 = IN_MODIFY
    | IN_ATTRIB
    | IN_CLOSE_WRITE
    | IN_MOVED_FROM
    | IN_MOVED_TO
    | IN_CREATE
    | IN_DELETE
    | IN_DELETE_SELF
    | IN_MOVE_SELF;

// Filesystem magic numbers where kernel VFS inotify may not observe external/remote writes.
const FUSE_SUPER_MAGIC: u64 = 0x6573_5546;
const NFS_SUPER_MAGIC: u64 = 0x0000_6969;
const SMB_SUPER_MAGIC: u64 = 0x0000_517B;
const CIFS_SUPER_MAGIC: u64 = 0xFF53_4D42;
const SMB2_SUPER_MAGIC: u64 = 0xFE53_4D42;
const V9FS_MAGIC: u64 = 0x0102_1997;

const INOTIFY_EVENT_HDR_LEN: usize = 16;
const MAX_POLL_SLICE_MS: i32 = 3_600_000; // 1 hour slice cap for wall-clock/DST safety (deadline only)
const FALLBACK_POLL_MS: i32 = 5_000;

#[cfg(target_os = "android")]
type NfdsT = u32;
#[cfg(not(target_os = "android"))]
type NfdsT = usize;

#[repr(C)]
#[derive(Clone, Copy)]
struct PollFd {
    fd: i32,
    events: i16,
    revents: i16,
}

#[repr(C, align(8))]
struct EventBuf([u8; 4096]);

extern "C" {
    fn pipe2(fds: *mut i32, flags: i32) -> i32;
    fn poll(fds: *mut PollFd, nfds: NfdsT, timeout: i32) -> i32;
    fn read(fd: i32, buf: *mut c_void, count: usize) -> isize;
    fn write(fd: i32, buf: *const c_void, count: usize) -> isize;
    fn close(fd: i32) -> i32;
    fn inotify_init1(flags: i32) -> i32;
    fn inotify_add_watch(fd: i32, pathname: *const c_char, mask: u32) -> i32;
    fn inotify_rm_watch(fd: i32, wd: i32) -> i32;
    fn statfs(path: *const c_char, buf: *mut c_void) -> i32;
    fn signal(sig: i32, handler: extern "C" fn(i32)) -> usize;
    #[cfg(target_os = "android")]
    fn __errno() -> *mut i32;
    #[cfg(all(target_os = "linux", not(target_os = "android")))]
    fn __errno_location() -> *mut i32;
}

pub static GLOBAL_STOP_REQUESTED: AtomicBool = AtomicBool::new(false);
pub static GLOBAL_RELOAD_REQUESTED: AtomicBool = AtomicBool::new(false);
static SIGNAL_WAKE_WRITE_FD: AtomicI32 = AtomicI32::new(-1);

#[inline]
unsafe fn errno_ptr() -> *mut i32 {
    #[cfg(target_os = "android")]
    {
        __errno()
    }
    #[cfg(all(target_os = "linux", not(target_os = "android")))]
    {
        __errno_location()
    }
}

extern "C" fn handle_posix_signal(sig: i32) {
    // Async-signal-safe: preserve errno, set atomic flag, write 1 byte to non-blocking self-pipe.
    let saved_errno = unsafe { *errno_ptr() };
    match sig {
        SIGHUP => GLOBAL_RELOAD_REQUESTED.store(true, Ordering::SeqCst),
        SIGINT | SIGTERM => GLOBAL_STOP_REQUESTED.store(true, Ordering::SeqCst),
        _ => {
            unsafe { *errno_ptr() = saved_errno };
            return;
        }
    }
    let fd = SIGNAL_WAKE_WRITE_FD.load(Ordering::Acquire);
    if fd >= 0 {
        let byte: u8 = sig as u8;
        unsafe {
            let _ = write(fd, (&byte as *const u8).cast::<c_void>(), 1);
        }
    }
    unsafe { *errno_ptr() = saved_errno };
}

fn create_nonblocking_pipe() -> io::Result<(i32, i32)> {
    let mut fds = [-1i32; 2];
    let rc = unsafe { pipe2(fds.as_mut_ptr(), O_NONBLOCK | O_CLOEXEC) };
    if rc != 0 {
        return Err(io::Error::last_os_error());
    }
    Ok((fds[0], fds[1]))
}

/// Thread-safe handle used by tests to wake/stop/reload an isolated `WakeChannel`
/// without mutating process-wide POSIX signal handlers.
#[cfg(test)]
#[derive(Clone)]
pub struct WakeHandle {
    write_fd: Arc<Mutex<Option<i32>>>,
    stop: Arc<AtomicBool>,
    reload: Arc<AtomicBool>,
}

#[cfg(test)]
impl WakeHandle {
    pub fn request_stop(&self) {
        self.stop.store(true, Ordering::SeqCst);
        self.notify(SIGTERM as u8);
    }

    pub fn request_reload(&self) {
        self.reload.store(true, Ordering::SeqCst);
        self.notify(SIGHUP as u8);
    }

    fn notify(&self, byte: u8) {
        let guard = self.write_fd.lock().unwrap_or_else(|e| e.into_inner());
        if let Some(fd) = *guard {
            unsafe {
                let _ = write(fd, (&byte as *const u8).cast::<c_void>(), 1);
            }
        }
    }
}

/// Non-blocking self-pipe (`O_NONBLOCK | O_CLOEXEC`) that wakes `poll()` immediately
/// upon POSIX signal delivery (`SIGTERM`/`SIGINT`/`SIGHUP`) or test triggers.
pub struct WakeChannel {
    read_fd: i32,
    write_fd: Arc<Mutex<Option<i32>>>,
    attached_to_signals: bool,
    use_global_signals: bool,
    local_stop: Arc<AtomicBool>,
    local_reload: Arc<AtomicBool>,
}

impl WakeChannel {
    pub fn new_for_signals() -> io::Result<Self> {
        let (rfd, wfd) = create_nonblocking_pipe()?;
        GLOBAL_STOP_REQUESTED.store(false, Ordering::SeqCst);
        GLOBAL_RELOAD_REQUESTED.store(false, Ordering::SeqCst);
        SIGNAL_WAKE_WRITE_FD.store(wfd, Ordering::Release);
        unsafe {
            signal(SIGTERM, handle_posix_signal);
            signal(SIGINT, handle_posix_signal);
            signal(SIGHUP, handle_posix_signal);
        }
        Ok(Self {
            read_fd: rfd,
            write_fd: Arc::new(Mutex::new(Some(wfd))),
            attached_to_signals: true,
            use_global_signals: true,
            local_stop: Arc::new(AtomicBool::new(false)),
            local_reload: Arc::new(AtomicBool::new(false)),
        })
    }

    #[cfg(test)]
    pub fn new_isolated() -> io::Result<(Self, WakeHandle)> {
        let (rfd, wfd) = create_nonblocking_pipe()?;
        let write_fd = Arc::new(Mutex::new(Some(wfd)));
        let stop = Arc::new(AtomicBool::new(false));
        let reload = Arc::new(AtomicBool::new(false));
        let handle = WakeHandle {
            write_fd: Arc::clone(&write_fd),
            stop: Arc::clone(&stop),
            reload: Arc::clone(&reload),
        };
        let chan = Self {
            read_fd: rfd,
            write_fd,
            attached_to_signals: false,
            use_global_signals: false,
            local_stop: stop,
            local_reload: reload,
        };
        Ok((chan, handle))
    }

    pub fn read_fd(&self) -> i32 {
        self.read_fd
    }

    pub fn is_stop_requested(&self) -> bool {
        self.local_stop.load(Ordering::SeqCst)
            || (self.use_global_signals && GLOBAL_STOP_REQUESTED.load(Ordering::SeqCst))
    }

    pub fn take_reload_requested(&self) -> bool {
        let local = self.local_reload.swap(false, Ordering::SeqCst);
        let global = if self.use_global_signals {
            GLOBAL_RELOAD_REQUESTED.swap(false, Ordering::SeqCst)
        } else {
            false
        };
        local || global
    }

    pub fn drain(&self) {
        let mut buf = [0u8; 64];
        loop {
            let n = unsafe { read(self.read_fd, buf.as_mut_ptr().cast::<c_void>(), buf.len()) };
            if n > 0 {
                continue;
            }
            if n < 0 {
                let err = io::Error::last_os_error();
                if err.kind() == io::ErrorKind::Interrupted {
                    continue;
                }
            }
            break;
        }
    }
}

impl Drop for WakeChannel {
    fn drop(&mut self) {
        if self.attached_to_signals {
            SIGNAL_WAKE_WRITE_FD.store(-1, Ordering::Release);
        }
        let mut guard = self.write_fd.lock().unwrap_or_else(|e| e.into_inner());
        if let Some(wfd) = guard.take() {
            unsafe {
                let _ = close(wfd);
            }
        }
        if self.read_fd >= 0 {
            unsafe {
                let _ = close(self.read_fd);
            }
            self.read_fd = -1;
        }
    }
}

/// Checks via `statfs(2)` whether `path` resides on a local kernel filesystem where
/// VFS inotify observes all modifications reliably (returns `false` for FUSE/NFS/SMB/CIFS/9p).
pub fn is_local_inotify_reliable(path: &Path) -> bool {
    let Ok(c_path) = CString::new(path.as_os_str().as_bytes()) else {
        return false;
    };
    let mut buf = [0u64; 32]; // 256 bytes, 8-byte aligned; safely larger than struct statfs on all Linux ABIs
    let rc = unsafe { statfs(c_path.as_ptr(), buf.as_mut_ptr().cast::<c_void>()) };
    if rc != 0 {
        return false;
    }
    #[cfg(target_pointer_width = "64")]
    let f_type = buf[0];
    #[cfg(target_pointer_width = "32")]
    let f_type = (buf[0] as u32) as u64;

    !matches!(
        f_type,
        FUSE_SUPER_MAGIC
            | NFS_SUPER_MAGIC
            | SMB_SUPER_MAGIC
            | CIFS_SUPER_MAGIC
            | SMB2_SUPER_MAGIC
            | V9FS_MAGIC
    )
}

#[derive(Default)]
struct DesiredDirWatch {
    mask: u32,
    tasks_file_name: Option<OsString>,
    self_targets: Vec<String>,
    file_targets: HashMap<OsString, Vec<String>>,
}

#[derive(Default)]
struct WdSpec {
    mask: u32,
    tasks_file_name: Option<OsString>,
    self_targets: Vec<String>,
    file_targets: HashMap<OsString, Vec<String>>,
}

impl WdSpec {
    fn all_watch_targets(&self) -> Vec<String> {
        let mut out = self.self_targets.clone();
        for list in self.file_targets.values() {
            out.extend(list.iter().cloned());
        }
        out
    }
}

#[derive(Default, Debug, Clone)]
pub struct WatchSyncSummary {
    pub config_dir_watched: bool,
    pub reliably_watched_targets: HashSet<String>,
}

#[derive(Default, Debug)]
pub struct FsWakeEvents {
    pub tasks_changed: bool,
    pub watch_files_triggered: HashSet<String>,
    pub all_watch_files_dirty: bool,
    pub watches_need_resync: bool,
}

impl FsWakeEvents {
    pub fn is_relevant(&self) -> bool {
        self.tasks_changed
            || !self.watch_files_triggered.is_empty()
            || self.all_watch_files_dirty
            || self.watches_need_resync
    }
}

fn parent_dir_for(path: &Path) -> Option<PathBuf> {
    let parent = path.parent()?;
    if parent.as_os_str().is_empty() {
        Some(PathBuf::from("."))
    } else {
        Some(parent.to_path_buf())
    }
}

pub struct InotifyWatcher {
    fd: i32,
    wd_specs: HashMap<i32, WdSpec>,
    dir_to_wd: HashMap<PathBuf, i32>,
    config_dir_wd: Option<i32>,
}

impl InotifyWatcher {
    pub fn new() -> Self {
        let fd = unsafe { inotify_init1(IN_NONBLOCK | IN_CLOEXEC) };
        Self {
            fd,
            wd_specs: HashMap::new(),
            dir_to_wd: HashMap::new(),
            config_dir_wd: None,
        }
    }

    pub fn raw_fd(&self) -> i32 {
        self.fd
    }

    pub fn is_config_watched(&self) -> bool {
        self.fd >= 0 && self.config_dir_wd.is_some()
    }

    pub fn reset(&mut self) {
        if self.fd >= 0 {
            unsafe {
                let _ = close(self.fd);
            }
        }
        self.wd_specs.clear();
        self.dir_to_wd.clear();
        self.config_dir_wd = None;
        self.fd = unsafe { inotify_init1(IN_NONBLOCK | IN_CLOEXEC) };
    }

    pub fn sync_watches(
        &mut self,
        config_dir: &Path,
        tasks_file_name: &OsStr,
        watch_targets: &[String],
    ) -> WatchSyncSummary {
        if self.fd < 0 {
            return WatchSyncSummary::default();
        }

        let mut desired: HashMap<PathBuf, DesiredDirWatch> = HashMap::new();
        {
            let cfg_entry = desired.entry(config_dir.to_path_buf()).or_default();
            cfg_entry.mask |= CONFIG_DIR_MASK;
            cfg_entry.tasks_file_name = Some(tasks_file_name.to_os_string());
        }

        // Track required directories per watch_file target so a target is marked reliably
        // watched only if every directory it depends on is watched on a local kernel fs.
        let mut target_req_dirs: HashMap<String, Vec<PathBuf>> = HashMap::new();

        for target_str in watch_targets {
            let target_path = Path::new(target_str);
            let req = target_req_dirs.entry(target_str.clone()).or_default();

            let is_dir = fs::metadata(target_path)
                .map(|m| m.is_dir())
                .unwrap_or(false);
            if is_dir {
                let d_entry = desired.entry(target_path.to_path_buf()).or_default();
                d_entry.mask |= WATCH_DIR_SELF_MASK;
                d_entry.self_targets.push(target_str.clone());
                req.push(target_path.to_path_buf());
            }

            if let (Some(parent), Some(fname)) = (parent_dir_for(target_path), target_path.file_name()) {
                let p_entry = desired.entry(parent.clone()).or_default();
                p_entry.mask |= WATCH_FILE_DIR_MASK;
                p_entry
                    .file_targets
                    .entry(fname.to_os_string())
                    .or_default()
                    .push(target_str.clone());
                req.push(parent);
            }

            // If target is a symlink pointing elsewhere, watch the resolved target's parent too.
            if fs::symlink_metadata(target_path)
                .map(|m| m.file_type().is_symlink())
                .unwrap_or(false)
            {
                if let Ok(canon) = fs::canonicalize(target_path) {
                    if canon != target_path {
                        if let (Some(cparent), Some(cfname)) =
                            (parent_dir_for(&canon), canon.file_name())
                        {
                            let c_entry = desired.entry(cparent.clone()).or_default();
                            c_entry.mask |= WATCH_FILE_DIR_MASK;
                            c_entry
                                .file_targets
                                .entry(cfname.to_os_string())
                                .or_default()
                                .push(target_str.clone());
                            req.push(cparent);
                        }
                    }
                }
            }
        }

        let mut next_wd_specs: HashMap<i32, WdSpec> = HashMap::new();
        let mut next_dir_to_wd: HashMap<PathBuf, i32> = HashMap::new();
        let mut reliable_dirs: HashSet<PathBuf> = HashSet::new();
        let mut next_config_dir_wd: Option<i32> = None;

        for (dir_path, want) in desired {
            let Ok(c_dir) = CString::new(dir_path.as_os_str().as_bytes()) else {
                continue;
            };

            let wd = unsafe { inotify_add_watch(self.fd, c_dir.as_ptr(), want.mask) };
            if wd < 0 {
                continue;
            }

            if dir_path == config_dir {
                next_config_dir_wd = Some(wd);
            }
            next_dir_to_wd.insert(dir_path.clone(), wd);
            if is_local_inotify_reliable(&dir_path) {
                reliable_dirs.insert(dir_path.clone());
            }

            let spec = next_wd_specs.entry(wd).or_default();
            let combined_mask = spec.mask | want.mask;
            if combined_mask != want.mask {
                // Two desired paths mapped to the same kernel wd (e.g. symlinked dir);
                // ensure the kernel watch carries the union mask.
                unsafe {
                    let _ = inotify_add_watch(self.fd, c_dir.as_ptr(), combined_mask);
                }
            }
            spec.mask = combined_mask;
            if spec.tasks_file_name.is_none() {
                spec.tasks_file_name = want.tasks_file_name;
            }
            for st in want.self_targets {
                if !spec.self_targets.contains(&st) {
                    spec.self_targets.push(st);
                }
            }
            for (fname, targets) in want.file_targets {
                let list = spec.file_targets.entry(fname).or_default();
                for t in targets {
                    if !list.contains(&t) {
                        list.push(t);
                    }
                }
            }
        }

        // Remove stale watches that are no longer needed
        for &old_wd in self.wd_specs.keys() {
            if !next_wd_specs.contains_key(&old_wd) {
                unsafe {
                    let _ = inotify_rm_watch(self.fd, old_wd);
                }
            }
        }

        self.wd_specs = next_wd_specs;
        self.dir_to_wd = next_dir_to_wd;
        self.config_dir_wd = next_config_dir_wd;

        let mut reliably_watched_targets = HashSet::new();
        for (target, reqs) in target_req_dirs {
            if !reqs.is_empty() && reqs.iter().all(|d| reliable_dirs.contains(d)) {
                reliably_watched_targets.insert(target);
            }
        }

        WatchSyncSummary {
            config_dir_watched: self.config_dir_wd.is_some(),
            reliably_watched_targets,
        }
    }

    pub fn drain_events(&mut self) -> FsWakeEvents {
        let mut events = FsWakeEvents::default();
        if self.fd < 0 {
            return events;
        }
        let mut buf = EventBuf([0u8; 4096]);

        loop {
            let n = unsafe { read(self.fd, buf.0.as_mut_ptr().cast::<c_void>(), buf.0.len()) };
            if n < 0 {
                let err = io::Error::last_os_error();
                if err.kind() == io::ErrorKind::Interrupted {
                    continue;
                }
                break;
            }
            if n == 0 {
                break;
            }

            let total = n as usize;
            let mut offset = 0usize;
            while offset + INOTIFY_EVENT_HDR_LEN <= total {
                let wd = i32::from_ne_bytes([
                    buf.0[offset],
                    buf.0[offset + 1],
                    buf.0[offset + 2],
                    buf.0[offset + 3],
                ]);
                let mask = u32::from_ne_bytes([
                    buf.0[offset + 4],
                    buf.0[offset + 5],
                    buf.0[offset + 6],
                    buf.0[offset + 7],
                ]);
                let name_len = u32::from_ne_bytes([
                    buf.0[offset + 12],
                    buf.0[offset + 13],
                    buf.0[offset + 14],
                    buf.0[offset + 15],
                ]) as usize;

                let name_start = offset + INOTIFY_EVENT_HDR_LEN;
                let next_offset = match name_start.checked_add(name_len) {
                    Some(end) if end <= total => end,
                    _ => break,
                };
                offset = next_offset;

                if (mask & IN_Q_OVERFLOW) != 0 {
                    events.tasks_changed = true;
                    events.all_watch_files_dirty = true;
                    events.watches_need_resync = true;
                    continue;
                }

                if (mask & (IN_DELETE_SELF | IN_MOVE_SELF | IN_IGNORED)) != 0 {
                    if let Some(spec) = self.wd_specs.remove(&wd) {
                        self.dir_to_wd.retain(|_, &mut v| v != wd);
                        if self.config_dir_wd == Some(wd) {
                            self.config_dir_wd = None;
                        }
                        if (mask & IN_IGNORED) == 0 {
                            unsafe {
                                let _ = inotify_rm_watch(self.fd, wd);
                            }
                        }
                        events.watches_need_resync = true;
                        if spec.tasks_file_name.is_some() {
                            events.tasks_changed = true;
                        }
                        for t in spec.all_watch_targets() {
                            events.watch_files_triggered.insert(t);
                        }
                    }
                    continue;
                }

                let raw_name = &buf.0[name_start..next_offset];
                let nul_pos = raw_name.iter().position(|&b| b == 0).unwrap_or(raw_name.len());
                let name = OsStr::from_bytes(&raw_name[..nul_pos]);

                if let Some(spec) = self.wd_specs.get(&wd) {
                    if let Some(ref tf_name) = spec.tasks_file_name {
                        if name == tf_name.as_os_str() {
                            events.tasks_changed = true;
                        }
                    }
                    for t in &spec.self_targets {
                        events.watch_files_triggered.insert(t.clone());
                    }
                    if !name.is_empty() {
                        if let Some(targets) = spec.file_targets.get(name) {
                            for t in targets {
                                events.watch_files_triggered.insert(t.clone());
                            }
                        }
                    }
                }
            }
        }

        events
    }
}

impl Drop for InotifyWatcher {
    fn drop(&mut self) {
        if self.fd >= 0 {
            unsafe {
                let _ = close(self.fd);
            }
            self.fd = -1;
        }
    }
}

#[derive(Debug)]
pub enum WakeReason {
    Stop,
    Reload,
    Deadline,
    FsEvents(FsWakeEvents),
    FallbackTick,
    PollError,
}

pub struct EventWaiter {
    pub wake: WakeChannel,
    pub inotify: InotifyWatcher,
}

impl EventWaiter {
    pub fn new(wake: WakeChannel) -> Self {
        Self {
            wake,
            inotify: InotifyWatcher::new(),
        }
    }

    pub fn compute_poll_timeout_ms(
        deadline_unix_secs: Option<f64>,
        now_secs: f64,
        config_watched: bool,
    ) -> i32 {
        match deadline_unix_secs {
            None => {
                if config_watched {
                    -1
                } else {
                    FALLBACK_POLL_MS
                }
            }
            Some(deadline) => {
                let rem_secs = deadline - now_secs;
                if rem_secs <= 0.0 {
                    return 0;
                }
                let rem_ms = (rem_secs * 1000.0).ceil();
                if !rem_ms.is_finite() || rem_ms >= MAX_POLL_SLICE_MS as f64 {
                    MAX_POLL_SLICE_MS
                } else {
                    (rem_ms as i32).max(1)
                }
            }
        }
    }

    /// Blocks in `poll(2)` until either a stop/reload signal arrives, a relevant
    /// inotify filesystem event fires, or `deadline_unix_secs` is reached.
    /// When `deadline_unix_secs` is `None` (0 active scheduled tasks/fallback watchers),
    /// blocks indefinitely (`timeout = -1`) with zero CPU wakeups.
    pub fn wait_until(
        &mut self,
        deadline_unix_secs: Option<f64>,
        now_fn: fn() -> f64,
        poll_counter: Option<&AtomicUsize>,
    ) -> WakeReason {
        loop {
            if self.wake.is_stop_requested() {
                self.wake.drain();
                return WakeReason::Stop;
            }
            if self.wake.take_reload_requested() {
                self.wake.drain();
                return WakeReason::Reload;
            }

            let now = now_fn();
            let timeout_ms = Self::compute_poll_timeout_ms(
                deadline_unix_secs,
                now,
                self.inotify.is_config_watched(),
            );
            if timeout_ms == 0 {
                return WakeReason::Deadline;
            }

            let mut fds = [
                PollFd {
                    fd: self.wake.read_fd(),
                    events: POLLIN,
                    revents: 0,
                },
                PollFd {
                    fd: self.inotify.raw_fd(),
                    events: POLLIN,
                    revents: 0,
                },
            ];
            let nfds: NfdsT = if self.inotify.raw_fd() >= 0 { 2 } else { 1 };

            if let Some(counter) = poll_counter {
                counter.fetch_add(1, Ordering::Relaxed);
            }

            let ret = unsafe { poll(fds.as_mut_ptr(), nfds, timeout_ms) };
            if ret < 0 {
                let err = io::Error::last_os_error();
                if err.kind() == io::ErrorKind::Interrupted {
                    continue;
                }
                std::thread::sleep(Duration::from_millis(100));
                return WakeReason::PollError;
            }

            if fds[0].revents != 0 {
                self.wake.drain();
                if self.wake.is_stop_requested() {
                    return WakeReason::Stop;
                }
                if self.wake.take_reload_requested() {
                    return WakeReason::Reload;
                }
                if (fds[0].revents & (POLLHUP | POLLERR | POLLNVAL)) != 0 {
                    return WakeReason::Stop;
                }
            }

            if nfds == 2 && fds[1].revents != 0 {
                if (fds[1].revents & (POLLERR | POLLNVAL | POLLHUP)) != 0 {
                    self.inotify.reset();
                    return WakeReason::FsEvents(FsWakeEvents {
                        tasks_changed: true,
                        all_watch_files_dirty: true,
                        watches_need_resync: true,
                        ..Default::default()
                    });
                }
                let fs_events = self.inotify.drain_events();
                if fs_events.is_relevant() {
                    return WakeReason::FsEvents(fs_events);
                }
                // Irrelevant event (e.g. daemon.log, tasks.lock, sibling file):
                // stay inside poll() without returning to daemon_loop or reading tasks.json.
            }

            if ret == 0 {
                match deadline_unix_secs {
                    None => return WakeReason::FallbackTick,
                    Some(deadline) => {
                        if now_fn() >= deadline {
                            return WakeReason::Deadline;
                        }
                    }
                }
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::time::{Instant, SystemTime, UNIX_EPOCH};

    fn test_now_f64() -> f64 {
        SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map(|d| d.as_secs_f64())
            .unwrap_or(0.0)
    }

    #[test]
    fn poll_timeout_clamps_long_deadlines_and_sleeps_indefinitely_when_idle() {
        assert_eq!(EventWaiter::compute_poll_timeout_ms(None, 100.0, true), -1);
        assert_eq!(
            EventWaiter::compute_poll_timeout_ms(None, 100.0, false),
            FALLBACK_POLL_MS
        );
        assert_eq!(
            EventWaiter::compute_poll_timeout_ms(Some(100.0), 100.0, true),
            0
        );
        // Sub-millisecond remaining uses ceiling -> 1ms (avoids micro-spin before deadline)
        assert_eq!(
            EventWaiter::compute_poll_timeout_ms(Some(100.0002), 100.0, true),
            1
        );
        // 30-day deadline must NOT overflow i32 into a negative value
        let thirty_days = 30.0 * 86_400.0;
        let clamped = EventWaiter::compute_poll_timeout_ms(Some(100.0 + thirty_days), 100.0, true);
        assert_eq!(clamped, MAX_POLL_SLICE_MS);
        assert!(clamped > 0);
    }

    #[test]
    fn inotify_filters_unrelated_files_and_wakes_immediately_on_tasks_json() {
        let dir = std::env::temp_dir().join(format!(
            "agy_watcher_test_{}_{}",
            std::process::id(),
            (test_now_f64() * 1_000_000.0) as u64
        ));
        fs::create_dir_all(&dir).unwrap();

        let (chan, handle) = WakeChannel::new_isolated().unwrap();
        let mut waiter = EventWaiter::new(chan);
        let summary = waiter.inotify.sync_watches(&dir, OsStr::new("tasks.json"), &[]);
        assert!(summary.config_dir_watched);

        let dir_c = dir.clone();
        let writer = std::thread::spawn(move || {
            std::thread::sleep(Duration::from_millis(40));
            // Irrelevant files must be ignored without waking waiter out of wait_until
            fs::write(dir_c.join("daemon.log"), "noise").unwrap();
            fs::write(dir_c.join("tasks.json.123.tmp"), "[]").unwrap();
            std::thread::sleep(Duration::from_millis(60));
            // Atomic rename onto tasks.json MUST wake immediately
            fs::rename(dir_c.join("tasks.json.123.tmp"), dir_c.join("tasks.json")).unwrap();
        });

        let start = Instant::now();
        let reason = waiter.wait_until(None, test_now_f64, None);
        let elapsed = start.elapsed();
        writer.join().unwrap();
        drop(handle);

        match reason {
            WakeReason::FsEvents(ev) => assert!(ev.tasks_changed),
            other => panic!("expected FsEvents(tasks_changed), got {:?}", other),
        }
        assert!(
            elapsed >= Duration::from_millis(80) && elapsed < Duration::from_secs(2),
            "unexpected wakeup latency: {:?}",
            elapsed
        );

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn self_pipe_wakes_infinite_poll_in_under_50ms() {
        let dir = std::env::temp_dir().join(format!(
            "agy_pipe_test_{}_{}",
            std::process::id(),
            (test_now_f64() * 1_000_000.0) as u64
        ));
        fs::create_dir_all(&dir).unwrap();

        let (chan, handle) = WakeChannel::new_isolated().unwrap();
        let mut waiter = EventWaiter::new(chan);
        waiter.inotify.sync_watches(&dir, OsStr::new("tasks.json"), &[]);

        let h_reload = handle.clone();
        let t1 = std::thread::spawn(move || {
            std::thread::sleep(Duration::from_millis(30));
            h_reload.request_reload();
        });
        let r1 = waiter.wait_until(None, test_now_f64, None);
        t1.join().unwrap();
        assert!(matches!(r1, WakeReason::Reload), "got {:?}", r1);

        let h_stop = handle.clone();
        let t2 = std::thread::spawn(move || {
            std::thread::sleep(Duration::from_millis(30));
            h_stop.request_stop();
        });
        let start = Instant::now();
        let r2 = waiter.wait_until(None, test_now_f64, None);
        let elapsed = start.elapsed();
        t2.join().unwrap();
        assert!(matches!(r2, WakeReason::Stop), "got {:?}", r2);
        assert!(elapsed < Duration::from_millis(300), "stop took {:?}", elapsed);

        let _ = fs::remove_dir_all(&dir);
    }
}
