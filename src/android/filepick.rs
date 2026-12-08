//! The `rfd::FileDialog` calls the app makes, on Android: the system's document picker
//! (android/java), whose picks are copied into the app's cache so they're plain files.

use std::path::PathBuf;

#[derive(Default)]
pub struct FileDialog {
    exts: Vec<String>,
}

impl FileDialog {
    pub fn new() -> Self {
        Self::default()
    }

    pub fn set_title(self, _title: impl Into<String>) -> Self {
        self
    }

    pub fn set_directory(self, _dir: impl AsRef<std::path::Path>) -> Self {
        self
    }

    pub fn add_filter(mut self, _name: impl Into<String>, exts: &[impl ToString]) -> Self {
        self.exts.extend(exts.iter().map(ToString::to_string));
        self
    }

    pub fn pick_file(self) -> Option<PathBuf> {
        crate::platform::pick_files(&self.exts, false).and_then(|f| f.into_iter().next())
    }

    pub fn pick_files(self) -> Option<Vec<PathBuf>> {
        crate::platform::pick_files(&self.exts, true)
    }

    /// Android apps can't write to a folder picked this way as a plain path: the download
    /// folder stays where it is.
    pub fn pick_folder(self) -> Option<PathBuf> {
        None
    }
}
