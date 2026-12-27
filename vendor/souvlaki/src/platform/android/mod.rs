//! ytm-rs: Android, through the app's Activity (android/java/com/ytmrs/app). It keeps a
//! MediaSession, which gives the notification, lock-screen and headset controls, and a
//! foreground service that keeps the app playing in the background. Their buttons come
//! back through [`crate::android_event`].

use std::sync::Mutex;

use jni::objects::{JObject, JValue};
use jni::{JNIEnv, JavaVM};

use crate::{LoopStatus, MediaControlEvent, MediaMetadata, MediaPlayback, MediaPosition, PlatformConfig};

#[derive(Debug)]
pub struct Error(String);

impl std::fmt::Display for Error {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> Result<(), std::fmt::Error> {
        write!(f, "{}", self.0)
    }
}

impl std::error::Error for Error {}

impl From<jni::errors::Error> for Error {
    fn from(e: jni::errors::Error) -> Self {
        Self(e.to_string())
    }
}

type Handler = Box<dyn Fn(MediaControlEvent) + Send>;
static HANDLER: Mutex<Option<Handler>> = Mutex::new(None);

/// A button of the notification, the lock screen or a headset: codes as MainActivity
/// sends them.
pub fn dispatch(code: i32, arg: i64) {
    let event = match code {
        0 => MediaControlEvent::Play,
        1 => MediaControlEvent::Pause,
        2 => MediaControlEvent::Toggle,
        3 => MediaControlEvent::Next,
        4 => MediaControlEvent::Previous,
        5 => MediaControlEvent::Stop,
        6 => MediaControlEvent::SetPosition(MediaPosition(std::time::Duration::from_millis(arg.max(0) as u64))),
        7 => MediaControlEvent::Raise,
        8 => MediaControlEvent::SetShuffle(arg != 0),
        9 => MediaControlEvent::SetLoopStatus(match arg {
            1 => LoopStatus::Playlist,
            2 => LoopStatus::Track,
            _ => LoopStatus::None,
        }),
        10 => MediaControlEvent::SetLiked(arg != 0),
        _ => return,
    };
    if let Some(h) = HANDLER.lock().unwrap().as_ref() {
        h(event);
    }
}

/// The VM and the Activity (MainActivity), as the app's android_main got them.
/// (ndk_context's object is the Application, which doesn't have the app's methods.)
static ACTIVITY: Mutex<Option<(usize, usize)>> = Mutex::new(None);

pub fn set_activity(vm: *mut std::ffi::c_void, activity: *mut std::ffi::c_void) {
    *ACTIVITY.lock().unwrap() = Some((vm as usize, activity as usize));
}

fn with_activity(f: impl FnOnce(&mut JNIEnv, &JObject) -> jni::errors::Result<()>) -> Result<(), Error> {
    let (vm, activity) = ACTIVITY.lock().unwrap().ok_or_else(|| Error("no Activity yet".into()))?;
    // SAFETY: set once from android-activity: the process' VM and a global reference to
    // the Activity, valid for the life of the process.
    let vm = unsafe { JavaVM::from_raw(vm as *mut _) }?;
    let mut env = vm.attach_current_thread()?;
    let activity = unsafe { JObject::from_raw(activity as *mut _) };
    let out = f(&mut env, &activity);
    if env.exception_check().unwrap_or(false) {
        let _ = env.exception_describe();
        let _ = env.exception_clear();
    }
    std::mem::forget(activity);
    Ok(out?)
}

pub struct MediaControls;

impl MediaControls {
    pub fn new(_config: PlatformConfig) -> Result<Self, Error> {
        Ok(Self)
    }

    pub fn attach<F>(&mut self, event_handler: F) -> Result<(), Error>
    where
        F: Fn(MediaControlEvent) + Send + 'static,
    {
        *HANDLER.lock().unwrap() = Some(Box::new(event_handler));
        Ok(())
    }

    pub fn detach(&mut self) -> Result<(), Error> {
        *HANDLER.lock().unwrap() = None;
        Ok(())
    }

    pub fn set_playback(&mut self, playback: MediaPlayback) -> Result<(), Error> {
        let (state, pos) = match playback {
            MediaPlayback::Stopped => (0, None),
            MediaPlayback::Paused { progress } => (1, progress),
            MediaPlayback::Playing { progress } => (2, progress),
        };
        let pos = pos.map_or(-1, |p| p.0.as_millis() as i64);
        with_activity(|env, a| env.call_method(a, "mediaPlayback", "(IJ)V", &[JValue::Int(state), JValue::Long(pos)]).map(drop))
    }

    /// Shuffle, repeat and the song's like, for their buttons. `liked`: none with no
    /// song, which leaves the button out.
    pub fn set_modes(&mut self, shuffle: bool, repeat: LoopStatus, liked: Option<bool>) -> Result<(), Error> {
        let repeat = match repeat {
            LoopStatus::None => 0,
            LoopStatus::Playlist => 1,
            LoopStatus::Track => 2,
        };
        let liked = liked.map_or(-1, i32::from);
        with_activity(|env, a| env.call_method(a, "mediaModes", "(ZII)V", &[JValue::Bool(shuffle.into()), JValue::Int(repeat), JValue::Int(liked)]).map(drop))
    }

    pub fn set_metadata(&mut self, m: MediaMetadata) -> Result<(), Error> {
        with_activity(|env, a| {
            let title = env.new_string(m.title.unwrap_or_default())?;
            let artist = env.new_string(m.artist.unwrap_or_default())?;
            let album = env.new_string(m.album.unwrap_or_default())?;
            let cover = env.new_string(m.cover_url.unwrap_or_default())?;
            let len = m.duration.map_or(-1, |d| d.as_millis() as i64);
            env.call_method(
                a,
                "mediaMetadata",
                "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;J)V",
                &[(&title).into(), (&artist).into(), (&album).into(), (&cover).into(), JValue::Long(len)],
            )
            .map(drop)
        })
    }
}
