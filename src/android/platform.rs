//! Android glue: the entry point the Activity calls, and the calls into its Java side.

use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, AtomicI32, AtomicI64, Ordering};
use std::sync::{Mutex, OnceLock};

use crossbeam_channel::Sender;
use jni::objects::{JClass, JObject, JObjectArray, JString, JValue};
use jni::sys::{jint, jlong};
use jni::{JNIEnv, JavaVM};

pub use android_activity::AndroidApp;

static APP: OnceLock<AndroidApp> = OnceLock::new();

/// The Activity, once `android_main` has run.
pub fn app() -> Option<AndroidApp> {
    APP.get().cloned()
}

/// Called by NativeActivity (through android-activity) on its own thread.
#[unsafe(no_mangle)]
fn android_main(app: AndroidApp) {
    android_logger::init_once(android_logger::Config::default().with_max_level(log::LevelFilter::Info).with_tag("ytm-rs"));
    let default = std::panic::take_hook();
    std::panic::set_hook(Box::new(move |info| {
        log::error!("thread '{}' {info}", std::thread::current().name().unwrap_or("<unnamed>"));
        default(info);
    }));
    // Settings, caches and downloads' bookkeeping: the app's private storage.
    if let Some(dir) = app.internal_data_path() {
        // SAFETY: before any thread of ours starts.
        unsafe { std::env::set_var("YTM_DATA_DIR", dir.join("data")) };
    }
    souvlaki::android_set_activity(app.vm_as_ptr(), app.activity_as_ptr());
    let _ = APP.set(app);
    if let Err(e) = crate::main() {
        log::error!("app ended: {e}");
    }
}

/// Runs `f` with the JNI environment of this thread and the Activity object.
fn with_activity<R>(f: impl FnOnce(&mut JNIEnv, &JObject) -> jni::errors::Result<R>) -> anyhow::Result<R> {
    // Not ndk_context's object: that's the Application, which hasn't MainActivity's methods.
    let app = app().ok_or_else(|| anyhow::anyhow!("no Activity yet"))?;
    // SAFETY: android-activity gives the process' VM and a global reference to the
    // Activity, valid for the life of the process.
    let vm = unsafe { JavaVM::from_raw(app.vm_as_ptr().cast()) }?;
    let mut env = vm.attach_current_thread()?;
    let activity = unsafe { JObject::from_raw(app.activity_as_ptr().cast()) };
    let out = f(&mut env, &activity);
    // A Java exception would otherwise be left pending on this thread.
    if env.exception_check().unwrap_or(false) {
        let _ = env.exception_describe();
        let _ = env.exception_clear();
    }
    // `activity` is borrowed from android-activity, not ours to delete.
    std::mem::forget(activity);
    Ok(out?)
}

static NEXT_TOKEN: AtomicI64 = AtomicI64::new(1);
type SignInDone = Box<dyn FnOnce(crate::login::Outcome) + Send>;
static SIGN_INS: Mutex<Vec<(i64, SignInDone)>> = Mutex::new(Vec::new());
static PICKS: Mutex<Vec<(i64, Sender<Option<Vec<PathBuf>>>)>> = Mutex::new(Vec::new());

/// Opens the Google or Spotify sign-in page in a WebView over the app.
pub fn sign_in(site: crate::login::Site, done: SignInDone) {
    let token = NEXT_TOKEN.fetch_add(1, Ordering::Relaxed);
    SIGN_INS.lock().unwrap().push((token, done));
    let called = with_activity(|env, activity| {
        let title = env.new_string(site.title())?;
        let start = env.new_string(site.start())?;
        let home = env.new_string(site.home())?;
        let cookie = env.new_string(site.session_cookie())?;
        env.call_method(
            activity,
            "signIn",
            "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;ZJ)V",
            &[(&title).into(), (&start).into(), (&home).into(), (&cookie).into(), JValue::Bool(matches!(site, crate::login::Site::Spotify).into()), JValue::Long(token)],
        )?;
        Ok(())
    });
    if let Err(e) = called {
        finish_sign_in(token, crate::login::Outcome::Failed(format!("could not open the sign-in page: {e:#}")));
    }
}

fn finish_sign_in(token: i64, outcome: crate::login::Outcome) {
    let done = {
        let mut pending = SIGN_INS.lock().unwrap();
        pending.iter().position(|(t, _)| *t == token).map(|at| pending.remove(at).1)
    };
    if let Some(done) = done {
        done(outcome);
    }
}

#[unsafe(no_mangle)]
extern "system" fn Java_com_ytmrs_app_MainActivity_nativeSignInDone(mut env: JNIEnv, _class: JClass, token: jlong, result: jint, value: JString) {
    let value: String = if value.is_null() { String::new() } else { env.get_string(&value).map(Into::into).unwrap_or_default() };
    finish_sign_in(
        token,
        match result {
            0 => crate::login::Outcome::Cookie(value),
            1 => crate::login::Outcome::Cancelled,
            _ => crate::login::Outcome::Failed(value),
        },
    );
}

/// Forgets the WebView's cookies, so the next sign-in starts fresh.
pub fn clear_cookies() {
    if let Err(e) = with_activity(|env, activity| env.call_method(activity, "clearCookies", "()V", &[]).map(drop)) {
        log::warn!("couldn't clear the sign-in cookies: {e:#}");
    }
}

/// The system's document picker, blocking until it closes: the picked files, copied into
/// the cache. `exts` narrows it to those kinds of file.
pub fn pick_files(exts: &[String], multiple: bool) -> Option<Vec<PathBuf>> {
    let token = NEXT_TOKEN.fetch_add(1, Ordering::Relaxed);
    let (tx, rx) = crossbeam_channel::bounded(1);
    PICKS.lock().unwrap().push((token, tx));
    let mut mimes: Vec<&str> = exts.iter().filter_map(|e| mime(e)).collect();
    mimes.dedup();
    if mimes.is_empty() {
        mimes.push("*/*");
    }
    let called = with_activity(|env, activity| {
        let array = env.new_object_array(mimes.len() as i32, "java/lang/String", JObject::null())?;
        for (i, m) in mimes.iter().enumerate() {
            let s = env.new_string(m)?;
            env.set_object_array_element(&array, i as i32, s)?;
        }
        env.call_method(activity, "pickFiles", "([Ljava/lang/String;ZJ)V", &[(&array).into(), JValue::Bool(multiple.into()), JValue::Long(token)])?;
        Ok(())
    });
    if let Err(e) = called {
        log::warn!("couldn't open the file picker: {e:#}");
        PICKS.lock().unwrap().retain(|(t, _)| *t != token);
        return None;
    }
    rx.recv().ok().flatten().filter(|f| !f.is_empty())
}

fn mime(ext: &str) -> Option<&'static str> {
    Some(match ext.to_ascii_lowercase().as_str() {
        "mp3" | "m4a" | "flac" | "ogg" | "wma" | "opus" | "wav" => "audio/*",
        "jpg" | "jpeg" | "png" | "webp" => "image/*",
        _ => return None,
    })
}

#[unsafe(no_mangle)]
extern "system" fn Java_com_ytmrs_app_MainActivity_nativeFilesPicked(mut env: JNIEnv, _class: JClass, token: jlong, paths: JObjectArray) {
    let files = (!paths.is_null()).then(|| {
        let n = env.get_array_length(&paths).unwrap_or(0);
        (0..n)
            .filter_map(|i| {
                let s = JString::from(env.get_object_array_element(&paths, i).ok()?);
                env.get_string(&s).ok().map(|s| PathBuf::from(String::from(s)))
            })
            .collect::<Vec<_>>()
    });
    let tx = {
        let mut pending = PICKS.lock().unwrap();
        pending.iter().position(|(t, _)| *t == token).map(|at| pending.remove(at).1)
    };
    if let Some(tx) = tx {
        let _ = tx.send(files);
    }
}

/// A button of the playback notification, the lock screen or a headset (MediaService).
#[unsafe(no_mangle)]
extern "system" fn Java_com_ytmrs_app_MediaService_nativeMediaEvent(_env: JNIEnv, _class: JClass, code: jint, arg: jlong) {
    souvlaki::android_event(code, arg);
}

/// What the status bar, the gesture bar, a camera's cutout and the keyboard cover of the
/// window, in pixels (left, top, right, bottom), as MainActivity last heard. The window runs
/// under all of them on every phone (see `edgeToEdge` there).
static INSETS: [AtomicI32; 4] = [AtomicI32::new(0), AtomicI32::new(0), AtomicI32::new(0), AtomicI32::new(0)];
static HAVE_INSETS: AtomicBool = AtomicBool::new(false);

#[unsafe(no_mangle)]
extern "system" fn Java_com_ytmrs_app_MainActivity_nativeInsets(_env: JNIEnv, _class: JClass, l: jint, t: jint, r: jint, b: jint) {
    for (slot, v) in INSETS.iter().zip([l, t, r, b]) {
        slot.store(v.max(0), Ordering::Relaxed);
    }
    HAVE_INSETS.store(true, Ordering::Relaxed);
}

/// The safe area, in points.
pub fn safe_area(pixels_per_point: f32) -> Option<egui::SafeAreaInsets> {
    if !HAVE_INSETS.load(Ordering::Relaxed) {
        return None;
    }
    let p = pixels_per_point.max(0.1);
    let [l, t, r, b] = INSETS.each_ref().map(|a| a.load(Ordering::Relaxed) as f32 / p);
    Some(egui::SafeAreaInsets(egui::epaint::MarginF32 { left: l, right: r, top: t, bottom: b }))
}

/// Links shared to the app, or opened with it, not yet taken.
static SHARED: Mutex<Vec<String>> = Mutex::new(Vec::new());

#[unsafe(no_mangle)]
extern "system" fn Java_com_ytmrs_app_MainActivity_nativeShared(mut env: JNIEnv, _class: JClass, text: JString) {
    if text.is_null() {
        return;
    }
    if let Ok(t) = env.get_string(&text) {
        SHARED.lock().unwrap().push(t.into());
    }
}

pub fn take_shared() -> Vec<String> {
    std::mem::take(&mut *SHARED.lock().unwrap())
}

/// What the on-screen keyboard typed (through `KeyboardView`), as egui events, not yet taken.
static TYPED: Mutex<Vec<egui::Event>> = Mutex::new(Vec::new());
/// To wake the app when the keyboard types: the UI thread's events don't.
static CTX: OnceLock<egui::Context> = OnceLock::new();

#[unsafe(no_mangle)]
extern "system" fn Java_com_ytmrs_app_KeyboardView_nativeIme(mut env: JNIEnv, _class: JClass, kind: jint, text: JString, before: jint, after: jint) {
    let text: String = if text.is_null() { String::new() } else { env.get_string(&text).map(Into::into).unwrap_or_default() };
    if let Some(events) = ime_events(kind, text, before, after) {
        TYPED.lock().unwrap().extend(events);
        if let Some(ctx) = CTX.get() {
            ctx.request_repaint();
        }
    }
}

/// `KeyboardView`'s kinds: 0 a commit, 1 the word being composed, 2 a delete around the
/// cursor, 3 the Search key.
fn ime_events(kind: jint, text: String, before: jint, after: jint) -> Option<Vec<egui::Event>> {
    use egui::{Event, ImeEvent, Key, Modifiers};
    Some(match kind {
        0 => vec![Event::Ime(ImeEvent::Commit(text))],
        1 => vec![Event::Ime(ImeEvent::Preedit { text, active_range_chars: None })],
        2 => vec![Event::Ime(ImeEvent::DeleteSurrounding { before_chars: before.max(0) as usize, after_chars: after.max(0) as usize })],
        3 => [true, false].map(|pressed| Event::Key { key: Key::Enter, physical_key: None, pressed, repeat: false, modifiers: Modifiers::NONE }).to_vec(),
        _ => return None,
    })
}

pub fn take_typed(ctx: &egui::Context) -> Vec<egui::Event> {
    CTX.get_or_init(|| ctx.clone());
    std::mem::take(&mut *TYPED.lock().unwrap())
}

/// The keyboard follows the text field with focus: shown when one takes it (or is tapped
/// again, after the keyboard was put away), hidden once none has had it for a moment.
/// Focus can drop for a frame as a field takes it or its suggestions open; hiding then
/// and showing again had some keyboards (Laban Key) close and ignore the show.
pub fn keyboard(want: bool, tapped: bool) {
    const HIDE_AFTER: std::time::Duration = std::time::Duration::from_millis(250);
    static STATE: Mutex<(bool, Option<std::time::Instant>)> = Mutex::new((false, None));
    let mut state = STATE.lock().unwrap();
    let (shown, unwanted_since) = &mut *state;
    let call = if want {
        *unwanted_since = None;
        (!*shown || tapped).then_some(true)
    } else if *shown {
        let since = *unwanted_since.get_or_insert_with(std::time::Instant::now);
        if since.elapsed() >= HIDE_AFTER {
            *unwanted_since = None;
            Some(false)
        } else {
            // Not yet: look again in a moment, with nothing else to draw a frame.
            if let Some(ctx) = CTX.get() {
                ctx.request_repaint_after(HIDE_AFTER);
            }
            None
        }
    } else {
        None
    };
    let Some(show) = call else { return };
    *shown = show;
    drop(state);
    if let Err(e) = with_activity(|env, activity| env.call_method(activity, "keyboard", "(Z)V", &[JValue::Bool(show.into())]).map(drop)) {
        log::warn!("couldn't {} the keyboard: {e:#}", if show { "show" } else { "hide" });
    }
}

/// The app's light or dark mode for Android (`None`: the phone's), so the start screen
/// matches it. Told only when it changes; Android 12 on keeps it for the next start.
pub fn night_mode(light: Option<bool>) {
    static TOLD: AtomicI32 = AtomicI32::new(-1);
    // UiModeManager's MODE_NIGHT_AUTO, _NO and _YES.
    let mode = match light {
        None => 0,
        Some(true) => 1,
        Some(false) => 2,
    };
    if TOLD.swap(mode, Ordering::Relaxed) == mode {
        return;
    }
    if let Err(e) = with_activity(|env, activity| env.call_method(activity, "nightMode", "(I)V", &[JValue::Int(mode)]).map(drop)) {
        log::warn!("couldn't set the night mode: {e:#}");
    }
}

/// A short message from the system, over whatever app is in front: for a press on the media
/// controls, when the app's own toasts aren't on screen.
pub fn system_toast(text: &str) {
    let shown = with_activity(|env, activity| {
        let text = env.new_string(text)?;
        env.call_method(activity, "systemToast", "(Ljava/lang/String;)V", &[(&text).into()]).map(drop)
    });
    if let Err(e) = shown {
        log::warn!("system toast: {e:?}");
    }
}

/// Opens a web link in the browser, or the app that takes it.
pub fn open_link(url: &str) -> anyhow::Result<()> {
    anyhow::ensure!(url.starts_with("https://") || url.starts_with("http://"), "not a web link");
    with_activity(|env, activity| {
        let url = env.new_string(url)?;
        env.call_method(activity, "openLink", "(Ljava/lang/String;)V", &[(&url).into()]).map(drop)
    })
}

/// The phone and its Android version, for a bug report: "Xiaomi 2201117TG, Android 13".
pub fn device() -> String {
    let read = with_activity(|env, _| {
        let mut field = |class: &str, name: &str| -> jni::errors::Result<String> {
            let value = env.get_static_field(class, name, "Ljava/lang/String;")?.l()?;
            Ok(env.get_string(&value.into())?.into())
        };
        let (maker, model) = (field("android/os/Build", "MANUFACTURER")?, field("android/os/Build", "MODEL")?);
        Ok(format!("{maker} {model}, Android {}", field("android/os/Build$VERSION", "RELEASE")?))
    });
    read.unwrap_or_else(|e| {
        log::warn!("couldn't read the phone's model: {e:#}");
        String::new()
    })
}

/// Back with nowhere left to go back to: to the home screen, the music playing on.
pub fn move_to_back() {
    if let Err(e) = with_activity(|env, activity| env.call_method(activity, "moveToBack", "()V", &[]).map(drop)) {
        log::warn!("couldn't go to the home screen: {e:#}");
    }
}
