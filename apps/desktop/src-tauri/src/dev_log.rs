//! Bound staging and development logs throughout the process lifetime. Keep the normal log filename and one
//! rotated file so existing Relay Dev collection commands can find them.

use chrono::{DateTime, TimeDelta, Utc};
use std::{
    fs::{self, File, OpenOptions},
    io::{self, Read, Seek, SeekFrom, Write},
    path::{Path, PathBuf},
};

const PART_LIMIT: u64 = 5 * 1024 * 1024;
const RETENTION: TimeDelta = TimeDelta::hours(24);
const CHECK_INTERVAL: TimeDelta = TimeDelta::minutes(1);

pub(crate) struct DevLog {
    path: PathBuf,
    rotated: PathBuf,
    current: Option<File>,
    size: u64,
    limit: u64,
    next_cleanup: DateTime<Utc>,
}

impl DevLog {
    #[cfg(any(feature = "dev-build", feature = "cloud-staging"))]
    pub(crate) fn open(path: &Path) -> io::Result<Self> {
        Self::open_at(path, Utc::now(), PART_LIMIT)
    }

    fn open_at(path: &Path, now: DateTime<Utc>, limit: u64) -> io::Result<Self> {
        if let Some(parent) = path.parent() {
            fs::create_dir_all(parent)?;
        }
        let mut log = Self {
            path: path.to_path_buf(),
            rotated: path.with_extension("log.1"),
            current: None,
            size: 0,
            limit,
            next_cleanup: now,
        };
        log.cleanup(now)?;
        Ok(log)
    }

    fn open_current(&mut self) -> io::Result<()> {
        let file = OpenOptions::new()
            .create(true)
            .append(true)
            .open(&self.path)?;
        self.size = file.metadata()?.len();
        self.current = Some(file);
        Ok(())
    }

    fn cleanup(&mut self, now: DateTime<Utc>) -> io::Result<()> {
        self.current.take();
        let cutoff = now - RETENTION;
        prune_file(&self.rotated, self.limit, cutoff)?;
        prune_file(&self.path, self.limit, cutoff)?;
        self.open_current()?;
        self.next_cleanup = now + CHECK_INTERVAL;
        Ok(())
    }

    fn write_at(&mut self, bytes: &[u8], now: DateTime<Utc>) -> io::Result<usize> {
        if now >= self.next_cleanup || self.current.is_none() {
            self.cleanup(now)?;
        }
        let length = bytes.len() as u64;
        if length > self.limit {
            // Tracing submits a complete formatted event. Skip one that cannot fit in a segment.
            return Ok(bytes.len());
        }
        if self.size + length > self.limit {
            self.cleanup(now)?;
            if self.size + length > self.limit {
                self.current.take();
                remove_if_present(&self.rotated)?;
                fs::rename(&self.path, &self.rotated)?;
                self.open_current()?;
            }
        }
        let result = self
            .current
            .as_mut()
            .expect("the current log is open")
            .write_all(bytes);
        if result.is_ok() {
            self.size += length;
        } else {
            // Recheck the actual on-disk size before attempting another write.
            self.current.take();
        }
        result.map(|()| bytes.len())
    }
}

impl Write for DevLog {
    fn write(&mut self, bytes: &[u8]) -> io::Result<usize> {
        self.write_at(bytes, Utc::now())
    }

    fn flush(&mut self) -> io::Result<()> {
        self.current.as_mut().map_or(Ok(()), File::flush)
    }
}

fn remove_if_present(path: &Path) -> io::Result<()> {
    match fs::remove_file(path) {
        Err(error) if error.kind() == io::ErrorKind::NotFound => Ok(()),
        result => result,
    }
}

fn prune_file(path: &Path, limit: u64, cutoff: DateTime<Utc>) -> io::Result<()> {
    let mut file = match File::open(path) {
        Ok(file) => file,
        Err(error) if error.kind() == io::ErrorKind::NotFound => return Ok(()),
        Err(error) => return Err(error),
    };
    let from = file.metadata()?.len().saturating_sub(limit);
    file.seek(SeekFrom::Start(from.saturating_sub(1)))?;
    // Read one byte before a bounded tail to distinguish a cut entry from an exact boundary.
    // Old builds could leave arbitrarily large files.
    let mut tail = Vec::new();
    file.take(limit + u64::from(from > 0))
        .read_to_end(&mut tail)?;
    let start = if from == 0 {
        0
    } else {
        tail.iter()
            .position(|&byte| byte == b'\n')
            .map_or(tail.len(), |end| end + 1)
    };
    let mut kept = Vec::with_capacity(tail.len());
    let mut keep_entry = false;
    for line in tail[start..].split_inclusive(|&byte| byte == b'\n') {
        if !line.ends_with(b"\n") {
            break;
        }
        let timestamp = line
            .iter()
            .position(|&byte| byte == b' ')
            .and_then(|end| std::str::from_utf8(&line[..end]).ok())
            .and_then(|text| DateTime::parse_from_rfc3339(text).ok());
        if let Some(timestamp) = timestamp {
            keep_entry = timestamp >= cutoff;
        }
        if keep_entry {
            kept.extend_from_slice(line);
        }
    }
    if kept.is_empty() {
        return remove_if_present(path);
    }
    if from != 0 || kept.len() != tail.len() {
        fs::write(path, kept)?;
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn time(seconds: i64) -> DateTime<Utc> {
        DateTime::from_timestamp(1_800_000_000 + seconds, 0).unwrap()
    }

    fn event(now: DateTime<Utc>, message: &str) -> String {
        format!("{} {message}\n", now.to_rfc3339())
    }

    #[test]
    fn dev_log_startup_prunes_entries_and_files_at_the_age_cutoff() {
        let directory = tempfile::tempdir().unwrap();
        let path = directory.path().join("munia.log");
        let rotated = path.with_extension("log.1");
        let older = event(time(0), "expired\n  expired details");
        let recent = event(time(1800), "recent\n  recent details");
        fs::write(&path, format!("{older}{recent}")).unwrap();
        fs::write(&rotated, older).unwrap();

        let _log = DevLog::open_at(&path, time(24 * 3600 + 60), PART_LIMIT).unwrap();

        assert_eq!(fs::read_to_string(&path).unwrap(), recent);
        assert!(!rotated.exists());
    }

    #[test]
    fn dev_log_continuous_writes_rotate_and_remove_expired_entries() {
        let directory = tempfile::tempdir().unwrap();
        let path = directory.path().join("munia.log");
        let rotated = path.with_extension("log.1");
        let limit = 110;
        let mut log = DevLog::open_at(&path, time(0), limit).unwrap();

        for index in 0..25 {
            let now = time(index * 60);
            log.write_at(event(now, "old entry").as_bytes(), now)
                .unwrap();
            let size: u64 = [path.as_path(), rotated.as_path()]
                .iter()
                .map(|path| fs::metadata(path).map_or(0, |metadata| metadata.len()))
                .sum();
            assert!(size <= 2 * limit);
        }
        assert!(rotated.exists());
        let later = time(26 * 3600);
        let recent = event(later, "recent entry");
        log.write_at(recent.as_bytes(), later).unwrap();
        assert_eq!(fs::read_to_string(&path).unwrap(), recent);
        assert!(!rotated.exists());
    }

    #[test]
    fn dev_log_startup_keeps_the_latest_complete_entries_in_oversize_files() {
        let directory = tempfile::tempdir().unwrap();
        let path = directory.path().join("munia.log");
        let rotated = path.with_extension("log.1");
        let latest = event(time(60), "last entry");
        let oversized = event(time(0), "earlier entry").repeat(50) + &latest;
        fs::write(&path, &oversized).unwrap();
        fs::write(&rotated, &oversized).unwrap();

        let _log = DevLog::open_at(&path, time(60), latest.len() as u64).unwrap();

        assert_eq!(fs::read_to_string(&path).unwrap(), latest);
        assert_eq!(fs::read_to_string(&rotated).unwrap(), latest);
    }
}
