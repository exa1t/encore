package com.ytmrs.app;

import android.Manifest;
import android.app.Dialog;
import android.app.NativeActivity;
import android.content.ClipData;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Color;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.OpenableColumns;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;

/**
 * The app's one screen. NativeActivity hands the window to the Rust side (android_main in
 * src/android/platform.rs), which draws the whole interface itself, as on desktop. What
 * only Java can do (the sign-in page, the file picker) is called from there, and each
 * answers through a native method with the token it was given.
 */
public class MainActivity extends NativeActivity {
    static {
        System.loadLibrary("ytm_rs");
    }

    private static final int PICK_FILES = 4101;

    static native void nativeSignInDone(long token, int result, String value);
    static native void nativeFilesPicked(long token, String[] paths);
    static native void nativeInsets(int left, int top, int right, int bottom);
    static native void nativeShared(String text);

    // Sign-in results, as src/android/platform.rs reads them.
    private static final int SIGNED_IN = 0, CANCELLED = 1, FAILED = 2;

    private long pickToken;
    private KeyboardView keyboardView;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        // First: super.onCreate starts the Rust side, which may report a song at once.
        MediaService.init(this);
        super.onCreate(savedInstanceState);
        // Android 13 on asks before an app may show notifications (the playback one).
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1);
        }
        edgeToEdge();
        splashExit();
        lightBars(!phoneNight());
        // Invisible: what the on-screen keyboard types into (see KeyboardView).
        keyboardView = new KeyboardView(this);
        addContentView(keyboardView, new ViewGroup.LayoutParams(1, 1));
        shared(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        shared(intent);
    }

    /** A link shared to the app ("Share" in another app), or opened with it. */
    private void shared(Intent intent) {
        if (intent == null) return;
        String text = null;
        if (Intent.ACTION_SEND.equals(intent.getAction())) text = intent.getStringExtra(Intent.EXTRA_TEXT);
        else if (Intent.ACTION_VIEW.equals(intent.getAction())) text = intent.getDataString();
        if (text != null && !text.isEmpty()) nativeShared(text);
        // Taken: not again on the next start.
        intent.setAction(Intent.ACTION_MAIN);
    }

    /**
     * The window runs under the status bar, the gesture bar and a camera's cutout on every
     * phone, and the Rust side keeps clear of them by what's reported here: that's the same
     * on all of them, where leaving it to each phone's own default isn't.
     */
    private void edgeToEdge() {
        Window w = getWindow();
        if (Build.VERSION.SDK_INT >= 30) {
            w.setDecorFitsSystemWindows(false);
        } else {
            w.getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        }
        w.setStatusBarColor(Color.TRANSPARENT);
        w.setNavigationBarColor(Color.TRANSPARENT);
        if (Build.VERSION.SDK_INT >= 29) w.setNavigationBarContrastEnforced(false);
        if (Build.VERSION.SDK_INT >= 28) {
            WindowManager.LayoutParams lp = w.getAttributes();
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            w.setAttributes(lp);
        }
        // The screen's fastest refresh rate (120 Hz and the like) at its current size: some
        // phones keep an app at 60 unless it asks.
        android.view.Display d = getWindowManager().getDefaultDisplay();
        android.view.Display.Mode now = d.getMode(), best = now;
        for (android.view.Display.Mode m : d.getSupportedModes()) {
            if (m.getPhysicalWidth() == now.getPhysicalWidth() && m.getPhysicalHeight() == now.getPhysicalHeight()
                    && m.getRefreshRate() > best.getRefreshRate()) best = m;
        }
        WindowManager.LayoutParams rate = w.getAttributes();
        rate.preferredDisplayModeId = best.getModeId();
        rate.preferredRefreshRate = best.getRefreshRate();
        w.setAttributes(rate);
        w.getDecorView().setOnApplyWindowInsetsListener((v, insets) -> {
            int l, t, r, b;
            if (Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                android.graphics.Insets ime = insets.getInsets(WindowInsets.Type.ime());
                l = bars.left; t = bars.top; r = bars.right; b = Math.max(bars.bottom, ime.bottom);
            } else {
                l = insets.getSystemWindowInsetLeft(); t = insets.getSystemWindowInsetTop();
                r = insets.getSystemWindowInsetRight(); b = insets.getSystemWindowInsetBottom();
            }
            nativeInsets(l, t, r, b);
            return v.onApplyWindowInsets(insets);
        });
        w.getDecorView().requestApplyInsets();
    }

    /**
     * Closed for good (swiped away, or cleared by the system). NativeActivity's own onDestroy
     * waits for the Rust side to return, which it never does (it runs as long as the app),
     * and Android calls the app frozen. So the music stops and the process ends here: the
     * next start is a fresh one. The app saves its state every 30 seconds as it goes.
     */
    @Override
    protected void onDestroy() {
        MediaService.shutdown();
        android.os.Process.killProcess(android.os.Process.myPid());
        super.onDestroy();
    }

    /**
     * Android 12 on: when the start screen goes, the logo grows and fades as the app
     * shows through, rather than cut away.
     */
    private void splashExit() {
        if (Build.VERSION.SDK_INT < 31) return;
        getSplashScreen().setOnExitAnimationListener(splash -> {
            View icon = splash.getIconView();
            if (icon != null) icon.animate().scaleX(1.35f).scaleY(1.35f).setDuration(320).start();
            splash.animate().alpha(0f).setDuration(320).withEndAction(splash::remove).start();
        });
    }

    /**
     * The app's light or dark mode (UiModeManager's MODE_NIGHT_AUTO, _NO or _YES), from the
     * Rust side when it changes. Android 12 on keeps it for this app, so the start screen
     * next time is the app's mode, not only the phone's.
     */
    public void nightMode(final int mode) {
        runOnUiThread(() -> {
            appMode = mode;
            if (Build.VERSION.SDK_INT >= 31) {
                android.app.UiModeManager ui = (android.app.UiModeManager) getSystemService(UI_MODE_SERVICE);
                if (ui != null) ui.setApplicationNightMode(mode);
            }
            lightBars(mode == 0 ? !phoneNight() : mode == 1);
        });
    }

    /** UiModeManager's mode the app last asked for: 0 (the phone's), 1 light, 2 dark. */
    private int appMode = 0;

    private boolean phoneNight() {
        return (getResources().getConfiguration().uiMode & android.content.res.Configuration.UI_MODE_NIGHT_MASK)
                == android.content.res.Configuration.UI_MODE_NIGHT_YES;
    }

    @Override
    public void onConfigurationChanged(android.content.res.Configuration config) {
        super.onConfigurationChanged(config);
        if (appMode == 0) lightBars(!phoneNight());
    }

    /** Dark status and gesture bar icons over light pages, light ones over dark. */
    private void lightBars(boolean light) {
        Window w = getWindow();
        if (Build.VERSION.SDK_INT >= 30) {
            int both = android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                    | android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
            android.view.WindowInsetsController c = w.getInsetsController();
            if (c != null) c.setSystemBarsAppearance(light ? both : 0, both);
        } else {
            View d = w.getDecorView();
            int both = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
            int flags = d.getSystemUiVisibility() & ~both;
            d.setSystemUiVisibility(light ? flags | both : flags);
        }
    }

    /** The on-screen keyboard, for a text field with focus (from the Rust side, each change). */
    public void keyboard(final boolean show) {
        runOnUiThread(() -> {
            if (keyboardView == null) return;
            if (show) keyboardView.show();
            else keyboardView.hide();
        });
    }

    /** Back from the first page: to the home screen, as other apps go, the music playing on. */
    public void moveToBack() {
        runOnUiThread(() -> moveTaskToBack(true));
    }

    /** A web link, in the browser or the app that takes it. */
    public void openLink(String url) {
        runOnUiThread(() -> {
            try {
                startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
            } catch (android.content.ActivityNotFoundException e) {
                android.util.Log.w("ytm-rs", "nothing on the phone opens links", e);
            }
        });
    }

    /** A message over whatever app is in front, for a press on the media controls. */
    public void systemToast(String text) {
        runOnUiThread(() -> android.widget.Toast.makeText(getApplicationContext(), text, android.widget.Toast.LENGTH_SHORT).show());
    }

    // ---------------------------------------------------------------- media session
    // Called by souvlaki's Android platform (vendor/souvlaki/src/platform/android).

    public void mediaMetadata(String title, String artist, String album, String cover, long lengthMs) {
        MediaService.setMetadata(title, artist, album, cover, lengthMs);
    }

    public void mediaPlayback(int state, long positionMs) {
        MediaService.setPlayback(state, positionMs);
    }

    public void mediaModes(boolean shuffle, int repeat, int liked) {
        MediaService.setModes(shuffle, repeat, liked);
    }

    // ---------------------------------------------------------------- sign-in

    /**
     * Opens `start` in a full-screen WebView. Once a page under `home` has loaded with
     * `sessionCookie` set, answers with the cookies for `home` (as a Cookie header), or
     * with that one cookie's value when `valueOnly`.
     */
    public void signIn(final String title, final String start, final String home, final String sessionCookie,
                       final boolean valueOnly, final long token) {
        runOnUiThread(() -> {
            final boolean[] answered = {false};
            final Dialog dialog = new Dialog(this, android.R.style.Theme_DeviceDefault_NoActionBar);

            LinearLayout root = new LinearLayout(this);
            root.setOrientation(LinearLayout.VERTICAL);
            root.setBackgroundColor(Color.rgb(18, 18, 18));

            LinearLayout bar = new LinearLayout(this);
            bar.setOrientation(LinearLayout.HORIZONTAL);
            bar.setGravity(Gravity.CENTER_VERTICAL);
            int pad = (int) (12 * getResources().getDisplayMetrics().density);
            bar.setPadding(pad, pad / 2, pad / 2, pad / 2);
            TextView label = new TextView(this);
            label.setText(title);
            label.setTextColor(Color.WHITE);
            label.setTextSize(17);
            bar.addView(label, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            Button close = new Button(this);
            close.setText("Cancel");
            close.setOnClickListener(v -> dialog.dismiss());
            bar.addView(close);
            root.addView(bar);

            final WebView web = new WebView(this);
            CookieManager cookies = CookieManager.getInstance();
            cookies.setAcceptCookie(true);
            cookies.setAcceptThirdPartyCookies(web, true);
            WebSettings s = web.getSettings();
            s.setJavaScriptEnabled(true);
            s.setDomStorageEnabled(true);
            // Google turns embedded browsers away from its sign-in ("This browser or app may
            // not be secure"); without the WebView marks the agent is the phone's Chrome.
            s.setUserAgentString(s.getUserAgentString().replace("; wv", "").replaceAll(" Version/[0-9.]+", ""));
            web.setWebViewClient(new WebViewClient() {
                @Override
                public void onPageFinished(WebView view, String url) {
                    if (answered[0] || url == null || !url.startsWith(home)) return;
                    String all = CookieManager.getInstance().getCookie(home);
                    String value = cookieValue(all, sessionCookie);
                    // Landing there signed out also gets here: only a signed-in session has it.
                    if (value == null) return;
                    answered[0] = true;
                    CookieManager.getInstance().flush();
                    nativeSignInDone(token, SIGNED_IN, valueOnly ? value : all);
                    dialog.dismiss();
                }
            });
            root.addView(web, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));

            dialog.setContentView(root);
            dialog.setOnDismissListener(d -> {
                if (!answered[0]) {
                    answered[0] = true;
                    nativeSignInDone(token, CANCELLED, null);
                }
                web.destroy();
            });
            try {
                dialog.show();
                web.loadUrl(start);
            } catch (RuntimeException e) {
                answered[0] = true;
                nativeSignInDone(token, FAILED, String.valueOf(e));
            }
        });
    }

    private static String cookieValue(String header, String name) {
        if (header == null) return null;
        for (String part : header.split(";")) {
            String p = part.trim();
            if (p.startsWith(name + "=")) return p.substring(name.length() + 1);
        }
        return null;
    }

    /** Signing out: the next sign-in starts with no Google or Spotify session. */
    public void clearCookies() {
        runOnUiThread(() -> {
            CookieManager.getInstance().removeAllCookies(null);
            CookieManager.getInstance().flush();
        });
    }

    // ---------------------------------------------------------------- file picker

    /** The system's document picker; picks are copied into the cache as plain files. */
    public void pickFiles(final String[] mimeTypes, final boolean multiple, final long token) {
        runOnUiThread(() -> {
            pickToken = token;
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType(mimeTypes.length == 1 ? mimeTypes[0] : "*/*");
            if (mimeTypes.length > 1) i.putExtra(Intent.EXTRA_MIME_TYPES, mimeTypes);
            i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, multiple);
            try {
                startActivityForResult(i, PICK_FILES);
            } catch (RuntimeException e) {
                nativeFilesPicked(token, null);
            }
        });
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != PICK_FILES) return;
        final long token = pickToken;
        if (resultCode != RESULT_OK || data == null) {
            nativeFilesPicked(token, null);
            return;
        }
        final ArrayList<Uri> uris = new ArrayList<>();
        ClipData clip = data.getClipData();
        if (clip != null) {
            for (int n = 0; n < clip.getItemCount(); n++) uris.add(clip.getItemAt(n).getUri());
        } else if (data.getData() != null) {
            uris.add(data.getData());
        }
        // Copying can take a while (a folder of songs): not on the UI thread.
        new Thread(() -> {
            File dir = new File(getCacheDir(), "picked");
            dir.mkdirs();
            ArrayList<String> paths = new ArrayList<>();
            for (Uri uri : uris) {
                File out = new File(dir, displayName(uri));
                try (InputStream in = getContentResolver().openInputStream(uri);
                     OutputStream o = new FileOutputStream(out)) {
                    byte[] buf = new byte[1 << 16];
                    for (int n; (n = in.read(buf)) > 0; ) o.write(buf, 0, n);
                    paths.add(out.getAbsolutePath());
                } catch (Exception e) {
                    // That one is left out.
                }
            }
            nativeFilesPicked(token, paths.toArray(new String[0]));
        }, "pick-copy").start();
    }

    private String displayName(Uri uri) {
        try (Cursor c = getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                String name = c.getString(0);
                if (name != null && !name.isEmpty()) return name.replace('/', '_');
            }
        } catch (RuntimeException e) {
            // Fall through to a made-up name.
        }
        return "file-" + System.nanoTime();
    }
}
