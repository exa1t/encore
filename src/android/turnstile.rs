//! Cloudflare Turnstile for the Better Lyrics API. The desktop app solves it in a webview
//! window of its own; on Android that isn't there yet, so that lyrics source is skipped
//! and the others are used.

use std::path::PathBuf;

pub const FLAG: &str = "--turnstile";

pub fn obtain(_profile_dir: PathBuf) -> anyhow::Result<String> {
    anyhow::bail!("Better Lyrics' Cloudflare check isn't available on Android yet")
}

pub fn child_main(_profile_dir: PathBuf) {}
