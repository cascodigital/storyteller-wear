package com.cascodigital.storyteller;

import android.app.*;
import android.content.*;
import android.os.*;
import android.util.Log;
import java.util.concurrent.atomic.AtomicBoolean;

/** Foreground service that downloads and indexes a Storyteller readaloud EPUB for offline Wear OS playback. */
public class Download extends Service {
    public static final String ACTION_CANCEL = "cancel";
    private static final String TAG = "StoryDownload";

    private final AtomicBoolean active = new AtomicBoolean();
    private final AtomicBoolean cancelled = new AtomicBoolean();
    private SharedPreferences state;
    private Notification.Builder notice;
    private NotificationManager notifications;
    static volatile String activeBook;
    private String bookId;

    @Override public IBinder onBind(Intent i) { return null; }

    @Override public int onStartCommand(Intent i, int flags, int startId) {
        if (i != null && ACTION_CANCEL.equals(i.getAction())) {
            cancelled.set(true);
            if (!active.get()) stopSelf();
            return START_NOT_STICKY;
        }
        if (i == null || i.getStringExtra("id") == null) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (!active.compareAndSet(false, true)) return START_NOT_STICKY;
        cancelled.set(false);
        bookId = i.getStringExtra("id");
        activeBook = bookId;
        String title = i.getStringExtra("title");
        state = getSharedPreferences("downloads", 0);
        notifications = getSystemService(NotificationManager.class);
        notifications.createNotificationChannel(new NotificationChannel(
                "downloads", getString(R.string.channel_downloads), NotificationManager.IMPORTANCE_LOW));
        notice = new Notification.Builder(this, "downloads")
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle(title)
                .setOnlyAlertOnce(true)
                .setOngoing(true)
                .setContentIntent(PendingIntent.getActivity(this, 0, new Intent(this, Main.class),
                        PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT));
        String prep = getString(R.string.dl_preparing);
        startForeground(78, notice.setContentText(prep).build());
        report(prep, -1, false);
        new Thread(() -> {
            PowerManager.WakeLock lock = getSystemService(PowerManager.class)
                    .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Storyteller:download");
            try {
                lock.acquire(3600000L);
                new Books(this).download(new Books.Book(bookId, title), new Books.Progress() {
                    int last = -2;
                    public void update(int percent) {
                        if (percent == last || cancelled.get()) return;
                        last = percent;
                        String message = percent < 0
                                ? getString(R.string.dl_indexing)
                                : getString(R.string.dl_progress, percent);
                        report(message, percent, false);
                        notifications.notify(78, notice.setContentText(message)
                                .setProgress(100, Math.max(0, percent), percent < 0).build());
                    }
                }, cancelled::get);
                report(getString(R.string.dl_done), 100, true);
            } catch (Books.Cancelled c) {
                report(getString(R.string.download_cancelled), -1, true);
            } catch (Exception e) {
                report(getString(R.string.dl_failed, Main.reason(e)), -1, true);
                Log.w(TAG, "Book download failed", e);
            } finally {
                if (lock.isHeld()) lock.release();
                activeBook = null;
                active.set(false);
                stopForeground(STOP_FOREGROUND_REMOVE);
                stopSelf();
            }
        }, "download-book").start();
        return START_NOT_STICKY;
    }

    private void report(String message, int percent, boolean finished) {
        state.edit()
                .putString("id", bookId)
                .putString("message", message)
                .putInt("percent", percent)
                .putBoolean("done", finished)
                .apply();
    }
}
