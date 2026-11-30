use std::fs::{self, File};
use std::io::Read;
use std::os::raw::c_int;

extern "C" {
    fn kill(pid: c_int, sig: c_int) -> c_int;
}

pub fn kill_orphan_cores(my_pid: i32) -> bool {
    let Ok(entries) = fs::read_dir("/proc") else {
        return false;
    };
    let mut killed = false;
    for entry in entries.flatten() {
        let name = entry.file_name();
        let Some(name_str) = name.to_str() else {
            continue;
        };
        let Ok(pid) = name_str.parse::<i32>() else {
            continue;
        };
        if pid <= 0 || pid == my_pid {
            continue;
        }
        let cmdline_path = entry.path().join("cmdline");
        let Ok(mut f) = File::open(&cmdline_path) else {
            continue;
        };
        let mut buf = [0u8; 512];
        let Ok(n) = f.read(&mut buf) else {
            continue;
        };
        if n > 0 {
            let cmd = String::from_utf8_lossy(&buf[..n]);
            if cmd.contains("language_server") || cmd.contains("liblanguage_server") {
                unsafe {
                    if kill(pid, 9) == 0 {
                        killed = true;
                    }
                }
            }
        }
    }
    killed
}
