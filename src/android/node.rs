//! No Node.js download on Android: yt-dlp doesn't run there either.

use std::path::{Path, PathBuf};

pub fn installed(_http: &reqwest::Client, _data_dir: &Path) -> Option<PathBuf> {
    None
}

pub fn fetch_later(_http: &reqwest::Client, _data_dir: &Path) {}
