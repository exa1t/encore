package com.ytmrs.app;

import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.widget.RemoteViews;

/**
 * The home-screen widget: the song playing, its cover, and Previous, Play/Pause and Next.
 * MediaService redraws it whenever the song or its state changes. With the app not
 * running, a tap anywhere on it opens the app.
 */
public class PlayerWidget extends AppWidgetProvider {
    static final String PRESS = "com.ytmrs.app.WIDGET";

    @Override
    public void onUpdate(Context c, AppWidgetManager m, int[] ids) {
        update(c);
    }

    @Override
    public void onReceive(Context c, Intent intent) {
        if (PRESS.equals(intent.getAction())) {
            int code = intent.getIntExtra("code", -1);
            if (MediaService.alive()) {
                MediaService.nativeMediaEvent(code, 0);
            } else {
                // The app isn't running (a stale widget): redraw it to open the app instead.
                update(c);
            }
            return;
        }
        super.onReceive(c, intent);
    }

    private static PendingIntent press(Context c, int code) {
        Intent i = new Intent(c, PlayerWidget.class).setAction(PRESS).putExtra("code", code);
        return PendingIntent.getBroadcast(c, 20 + code, i, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    /** Redraws every copy of the widget from what MediaService last heard. */
    static void update(Context c) {
        AppWidgetManager m = AppWidgetManager.getInstance(c);
        ComponentName me = new ComponentName(c, PlayerWidget.class);
        if (m.getAppWidgetIds(me).length == 0) return;
        RemoteViews v = new RemoteViews(c.getPackageName(), R.layout.player_widget);
        String title = MediaService.title();
        v.setTextViewText(R.id.widget_title, title.isEmpty() ? "ytm-rs" : title);
        v.setTextViewText(R.id.widget_artist, MediaService.artist());
        Bitmap cover = MediaService.smallCover();
        if (cover != null) v.setImageViewBitmap(R.id.widget_cover, cover);
        else v.setImageViewResource(R.id.widget_cover, R.mipmap.ic_launcher);
        v.setImageViewResource(R.id.widget_play, MediaService.playing() ? android.R.drawable.ic_media_pause : android.R.drawable.ic_media_play);
        Intent open = new Intent(c, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent opens = PendingIntent.getActivity(c, 30, open, PendingIntent.FLAG_IMMUTABLE);
        v.setOnClickPendingIntent(R.id.widget_root, opens);
        // With the app not running, every button opens it (Android lets a widget start the
        // app, not a background receiver); running, they work the player.
        boolean alive = MediaService.alive();
        v.setOnClickPendingIntent(R.id.widget_prev, alive ? press(c, MediaService.PREVIOUS) : opens);
        v.setOnClickPendingIntent(R.id.widget_play, alive ? press(c, MediaService.TOGGLE) : opens);
        v.setOnClickPendingIntent(R.id.widget_next, alive ? press(c, MediaService.NEXT) : opens);
        m.updateAppWidget(me, v);
    }
}
