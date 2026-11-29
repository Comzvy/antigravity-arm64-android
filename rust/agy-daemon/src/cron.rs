#[repr(C)]
#[derive(Default)]
struct Tm {
    tm_sec: i32,
    tm_min: i32,
    tm_hour: i32,
    tm_mday: i32,
    tm_mon: i32,
    tm_year: i32,
    tm_wday: i32,
    tm_yday: i32,
    tm_isdst: i32,
    tm_gmtoff: isize,
    tm_zone: *const u8,
}

extern "C" {
    fn localtime_r(timep: *const i64, result: *mut Tm) -> *mut Tm;
}

#[derive(Clone, Copy, Debug)]
pub struct LocalTime {
    pub year: i32,
    pub mon: i32,  // 1..=12
    pub mday: i32, // 1..=31
    pub hour: i32, // 0..=23
    pub min: i32,  // 0..=59
    pub sec: i32,  // 0..=59
    pub wday: i32, // 0=Sun..=6=Sat
}

pub fn local_now(unix_secs: i64) -> LocalTime {
    let mut tm = Tm::default();
    unsafe {
        localtime_r(&unix_secs, &mut tm);
    }
    LocalTime {
        year: tm.tm_year + 1900,
        mon: tm.tm_mon + 1,
        mday: tm.tm_mday,
        hour: tm.tm_hour,
        min: tm.tm_min,
        sec: tm.tm_sec,
        wday: tm.tm_wday,
    }
}

pub fn format_timestamp(unix_secs: i64) -> String {
    let lt = local_now(unix_secs);
    format!(
        "{:04}-{:02}-{:02} {:02}:{:02}:{:02}",
        lt.year, lt.mon, lt.mday, lt.hour, lt.min, lt.sec
    )
}

pub fn parse_duration(s: &str) -> Result<u64, String> {
    let t = s.trim();
    if let Some(v) = t.strip_suffix('h') {
        let f: f64 = v.parse().map_err(|_| format!("invalid duration: {}", s))?;
        return Ok((f * 3600.0) as u64);
    }
    if let Some(v) = t.strip_suffix('m') {
        let f: f64 = v.parse().map_err(|_| format!("invalid duration: {}", s))?;
        return Ok((f * 60.0) as u64);
    }
    if let Some(v) = t.strip_suffix('s') {
        let f: f64 = v.parse().map_err(|_| format!("invalid duration: {}", s))?;
        return Ok(f as u64);
    }
    t.parse::<u64>()
        .map_err(|_| format!("invalid duration: {}", s))
}

fn match_cron_field(val: i32, pattern: &str, min_val: i32) -> bool {
    let pat = pattern.trim();
    if pat == "*" {
        return true;
    }
    for part in pat.split(',') {
        let part = part.trim();
        if part.is_empty() {
            continue;
        }
        if let Some((base, step_str)) = part.split_once('/') {
            let Ok(step) = step_str.parse::<i32>() else {
                continue;
            };
            if step <= 0 {
                continue;
            }
            if base == "*" {
                if (val - min_val) % step == 0 {
                    return true;
                }
            } else if let Ok(start) = base.parse::<i32>() {
                if val >= start && (val - start) % step == 0 {
                    return true;
                }
            }
        } else if let Some((start_s, end_s)) = part.split_once('-') {
            if let (Ok(start), Ok(end)) = (start_s.parse::<i32>(), end_s.parse::<i32>()) {
                if val >= start && val <= end {
                    return true;
                }
            }
        } else if let Ok(exact) = part.parse::<i32>() {
            if val == exact {
                return true;
            }
        }
    }
    false
}

pub fn matches_cron(expr: &str, lt: LocalTime) -> bool {
    let fields: Vec<&str> = expr.split_whitespace().collect();
    if fields.len() != 5 {
        return false;
    }
    match_cron_field(lt.min, fields[0], 0)
        && match_cron_field(lt.hour, fields[1], 0)
        && match_cron_field(lt.mday, fields[2], 1)
        && match_cron_field(lt.mon, fields[3], 1)
        && match_cron_field(lt.wday, fields[4], 0)
}

#[cfg(test)]
mod tests {
    use super::{matches_cron, parse_duration, LocalTime};

    #[test]
    fn duration_parsing() {
        assert_eq!(parse_duration("4h").unwrap(), 14400);
        assert_eq!(parse_duration("30m").unwrap(), 1800);
        assert_eq!(parse_duration("15s").unwrap(), 15);
        assert_eq!(parse_duration("60").unwrap(), 60);
    }

    #[test]
    fn cron_matching() {
        let dt = LocalTime {
            year: 2026,
            mon: 11,
            mday: 29,
            hour: 3,
            min: 15,
            sec: 0,
            wday: 0,
        };
        assert!(matches_cron("*/5 3 * * 0", dt));
        assert!(matches_cron("15 1-5 29 11 *", dt));
        assert!(!matches_cron("0 3 * * *", dt));
    }
}
