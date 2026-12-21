package com.cascodigital.storyteller;

import android.app.*;
import android.content.*;
import android.media.*;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Standalone Wear OS audiobook playback service with MediaSession controls and Storyteller position sync. */
public class Player extends Service {
    public static final String PLAY = "play", PAUSE = "pause", TOGGLE = "toggle", BACK = "back",
            FORWARD = "forward", SYNC = "sync", SPEED = "speed", STOP = "stop", FORGET = "forget";
    public static final float[] SPEEDS = { 1.0f, 1.25f, 1.5f, 1.75f, 2.0f };
    private static final int NOTICE = 41;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService network = Executors.newSingleThreadExecutor();
    private Books books;
    private Books.Book book;
    private String[] files;
    private SharedPreferences state, bookmark;
    private MediaPlayer media;
    private MediaSession session;
    private AudioManager manager;
    private AudioFocusRequest focus;
    private int track, position, generation;
    private float speed = 1.0f;
    private long stamp, lastPush;
    private String uploadBook = "";
    private long uploadStamp = -1;
    private boolean playing, waiting, resumeOnFocus, destroyed, ended;
    private final Runnable stopIdle = () -> { if (!this.playing && !this.waiting) stopSelf(); };
    private String status = "";

    @Override public void onCreate() {
        super.onCreate();
        books = new Books(this);
        state = getSharedPreferences("player", MODE_PRIVATE);
        speed = sanitizeSpeed(state.getFloat("speed", 1.0f));
        state.edit().putBoolean("playing", false).putFloat("speed", speed).apply();
        manager = (AudioManager) getSystemService(AUDIO_SERVICE);
        AudioAttributes attr = new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build();
        focus = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(attr)
                .setWillPauseWhenDucked(true)
                .setOnAudioFocusChangeListener(change -> {
                    if (change == AudioManager.AUDIOFOCUS_GAIN && resumeOnFocus) {
                        resumeOnFocus = false;
                        if (!playing && !waiting && book != null) startAudio();
                    } else if (change < 0) {
                        boolean resume = playing && change != AudioManager.AUDIOFOCUS_LOSS;
                        pause(resume);
                    }
                }, handler)
                .build();
        session = new MediaSession(this, "Storyteller");
        session.setCallback(new MediaSession.Callback() {
            @Override public void onPlay() { if (!waiting && !playing) resume(); }
            @Override public void onPause() { pause(false); }
            @Override public void onStop() { pause(false); stopSelf(); }
            @Override public void onSeekTo(long pos) { seekTo(pos); }
            @Override public void onRewind() { skip(-15000); }
            @Override public void onFastForward() { skip(30000); }
            @Override public void onSkipToPrevious() { skip(-15000); }
            @Override public void onSkipToNext() { skip(30000); }
        }, handler);
        session.setActive(true);
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        nm.createNotificationChannel(new NotificationChannel(
                "playback", getString(R.string.channel_playback), NotificationManager.IMPORTANCE_LOW));
        IntentFilter noisy = new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(headphones, noisy, Context.RECEIVER_EXPORTED);
        else registerReceiver(headphones, noisy);
        handler.post(tick);
    }

    static float sanitizeSpeed(float s) {
        for (float allowed : SPEEDS) if (Math.abs(allowed - s) < 0.02f) return allowed;
        return 1.0f;
    }

    static float nextSpeed(float current) {
        for (int i = 0; i < SPEEDS.length; i++) {
            if (Math.abs(SPEEDS[i] - current) < 0.02f) return SPEEDS[(i + 1) % SPEEDS.length];
        }
        return SPEEDS[0];
    }

    private final BroadcastReceiver headphones = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) { if (playing || waiting) pause(false); }
    };

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        startForeground(NOTICE, notification());
        String action = intent == null ? null : intent.getAction();
        if (FORGET.equals(action)) {
            String targetId = intent.getStringExtra("id");
            if (book != null && (targetId == null || targetId.equals(book.id))) {
                ++generation;
                waiting = false;
                resumeOnFocus = false;
                if (playing && media != null) {
                    try { media.pause(); } catch (IllegalStateException ignored) {}
                }
                playing = false;
                manager.abandonAudioFocusRequest(focus);
                releaseMedia();
                book = null;
                files = null;
                state.edit().clear().putFloat("speed", speed).apply();
            }
            if (book == null) stopSelf();
            return START_NOT_STICKY;
        }
        try {
            String id = intent == null ? null : intent.getStringExtra("id");
            if (id == null && book == null) id = state.getString("id", null);
            if (id != null && (book == null || !id.equals(book.id))) {
                String title = intent == null ? null : intent.getStringExtra("title");
                if (title == null) title = state.getString("title", getString(R.string.app_name));
                select(new Books.Book(id, title));
            }
            if (STOP.equals(action)) { pause(false); stopSelf(); }
            else if (PAUSE.equals(action)) { pause(false); }
            else if (TOGGLE.equals(action) && (playing || waiting)) { pause(false); }
            else if (BACK.equals(action)) { skip(-15000); }
            else if (FORWARD.equals(action)) { skip(30000); }
            else if (SYNC.equals(action)) { synchronize(playing || waiting); }
            else if (SPEED.equals(action)) { cycleSpeed(); }
            else if ((PLAY.equals(action) || TOGGLE.equals(action)) && !playing && !waiting) { resume(); }
        } catch (Exception e) {
            fail(e);
        }
        return START_NOT_STICKY;
    }

    private void cycleSpeed() {
        speed = nextSpeed(speed);
        if (playing && media != null) {
            try {
                media.setPlaybackParams(media.getPlaybackParams().setSpeed(speed));
            } catch (Exception ignored) {}
        }
        report(status.isEmpty() ? getString(playing ? R.string.st_playing : R.string.st_paused) : status, "");
    }

    private void select(Books.Book next) throws Exception {
        if (book != null) pause(false);
        releaseMedia();
        book = next;
        files = null;
        bookmark = getSharedPreferences("progress-" + book.id, MODE_PRIVATE);
        track = bookmark.getInt("track", 0);
        position = bookmark.getInt("position", 0);
        stamp = bookmark.getLong("stamp", 0);
        ended = bookmark.getBoolean("ended", false);
        files = books.open(book).files;
        if (files.length == 0) throw new IllegalStateException("No local audio tracks");
        if (track < 0 || track >= files.length) { track = 0; position = 0; }
        report(getString(R.string.st_ready), "");
    }

    private void resume() { synchronize(true); }
    private void synchronize(boolean start) { synchronize(start, null); }

    private void synchronize(boolean start, Runnable after) {
        if (book == null || files == null) return;
        if (playing) { capture(); media.pause(); playing = false; }
        int request = ++generation;
        Books.Book target = book;
        waiting = true;
        report(getString(R.string.st_syncing), "");
        network.execute(() -> {
            Books.Pos remote = null;
            String message = "";
            boolean pushed = false;
            try {
                remote = books.pull(target);
                boolean localNewer = stamp > 0 && (remote == null || stamp > remote.timestamp);
                if (localNewer && (bookmark.getBoolean("dirty", false) || !start)) {
                    books.push(target, new Books.Pos(track, position, stamp));
                    pushed = true;
                }
            } catch (Exception e) {
                message = getString(R.string.st_sync_err, reason(e));
            }
            Books.Pos result = remote;
            String detail = message;
            boolean wasPushed = pushed;
            handler.post(() -> {
                if (destroyed || request != generation) return;
                waiting = false;
                if (wasPushed) {
                    bookmark.edit().putBoolean("dirty", false).apply();
                } else if (result != null && result.timestamp > stamp && result.track >= 0 && result.track < files.length) {
                    releaseMedia();
                    track = result.track;
                    position = Math.max(0, result.ms);
                    stamp = result.timestamp;
                    ended = false;
                    save(false);
                } else if (detail.isEmpty() && bookmark.getBoolean("dirty", false)) {
                    upload();
                }
                if (start) {
                    if (ended) { track = 0; position = 0; ended = false; releaseMedia(); }
                    startAudio();
                    if (playing && !detail.isEmpty()) report(getString(R.string.st_playing_offline), detail);
                } else {
                    report(getString(detail.isEmpty() ? R.string.st_synced : R.string.st_local_pos), detail);
                }
                if (after != null) after.run();
            });
        });
    }

    private void startAudio() {
        if (book == null || files == null) return;
        try {
            if (manager.requestAudioFocus(focus) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                report(getString(R.string.st_paused), getString(R.string.st_no_focus));
                return;
            }
            prepareMedia();
            position = Math.max(0, Math.min(position, Math.max(0, media.getDuration() - 1)));
            media.seekTo(position, MediaPlayer.SEEK_CLOSEST);
            try {
                PlaybackParams params = media.getPlaybackParams();
                params.setSpeed(speed);
                media.setPlaybackParams(params);
            } catch (Exception ignored) {
                media.start();
            }
            if (!media.isPlaying()) media.start();
            playing = true;
            report(getString(R.string.st_playing), "");
        } catch (Exception e) {
            fail(e);
        }
    }

    private void prepareMedia() throws Exception {
        if (media != null) return;
        MediaPlayer p = new MediaPlayer();
        media = p;
        p.setWakeMode(this, PowerManager.PARTIAL_WAKE_LOCK);
        p.setAudioAttributes(new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build());
        p.setDataSource(files[track]);
        p.prepare();
        p.setOnErrorListener((m, w, x) -> {
            if (m == media) fail(new IllegalStateException("Audio error " + w + "/" + x));
            return true;
        });
        p.setOnCompletionListener(m -> {
            if (m != media) return;
            position = m.getDuration();
            playing = false;
            mark();
            upload();
            releaseMedia();
            if (track + 1 < files.length) {
                track++;
                position = 0;
                mark();
                startAudio();
            } else {
                ended = true;
                save(true);
                manager.abandonAudioFocusRequest(focus);
                report(getString(R.string.st_completed), "");
            }
        });
    }

    private void capture() {
        if (playing && media != null) {
            int now;
            try { now = media.getCurrentPosition(); } catch (IllegalStateException e) { return; }
            if (now != position) { position = now; mark(); }
        }
    }

    private void mark() { stamp = Math.max(System.currentTimeMillis(), stamp + 1); save(true); }

    private void save(boolean dirty) {
        bookmark.edit()
                .putInt("track", track)
                .putInt("position", position)
                .putLong("stamp", stamp)
                .putBoolean("ended", ended)
                .putBoolean("dirty", dirty)
                .apply();
    }

    private void upload() {
        if (book == null || bookmark == null || !bookmark.getBoolean("dirty", false) || stamp <= 0) return;
        Books.Book target = book;
        Books.Pos checkpoint = new Books.Pos(track, position, stamp);
        SharedPreferences saved = bookmark;
        if (target.id.equals(uploadBook) && checkpoint.timestamp == uploadStamp) return;
        uploadBook = target.id;
        uploadStamp = checkpoint.timestamp;
        lastPush = SystemClock.elapsedRealtime();
        network.execute(() -> {
            try {
                books.push(target, checkpoint);
                handler.post(() -> {
                    if (saved.getLong("stamp", 0) == checkpoint.timestamp) {
                        saved.edit().putBoolean("dirty", false).apply();
                    }
                });
            } catch (Exception e) {
                handler.post(() -> {
                    if (target.id.equals(uploadBook) && checkpoint.timestamp == uploadStamp) uploadStamp = -1;
                    if (!destroyed && book != null && book.id.equals(target.id)) {
                        state.edit().putString("error", getString(R.string.st_saved_watch, reason(e))).apply();
                    }
                });
            }
        });
    }

    private void pause(boolean retainFocus) {
        ++generation;
        waiting = false;
        resumeOnFocus = retainFocus;
        if (playing && media != null) {
            capture();
            try { media.pause(); } catch (IllegalStateException ignored) {}
        }
        playing = false;
        if (!retainFocus) manager.abandonAudioFocusRequest(focus);
        upload();
        report(getString(R.string.st_paused), "");
    }

    private void seekTo(long requested) {
        if (media == null || waiting) return;
        try {
            position = (int) Math.max(0, Math.min(requested, media.getDuration() - 1L));
            media.seekTo(position, MediaPlayer.SEEK_CLOSEST);
            ended = false;
            mark();
            upload();
            report(getString(playing ? R.string.st_playing : R.string.st_paused), "");
        } catch (Exception e) {
            fail(e);
        }
    }

    private void skip(int delta) {
        if (book == null || files == null || waiting) return;
        if (media == null && !playing) {
            synchronize(false, () -> performSkip(delta));
            return;
        }
        performSkip(delta);
    }

    private void performSkip(int delta) {
        try {
            boolean active = playing;
            long goal = (active ? media.getCurrentPosition() : position) + (long) delta;
            prepareMedia();
            while (goal >= media.getDuration() && track + 1 < files.length) {
                goal -= media.getDuration();
                releaseMedia();
                track++;
                prepareMedia();
            }
            while (goal < 0 && track > 0) {
                releaseMedia();
                track--;
                prepareMedia();
                goal += media.getDuration();
            }
            seekTo(goal);
            if (active && media != null && !media.isPlaying()) startAudio();
        } catch (Exception e) {
            fail(e);
        }
    }

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (destroyed) return;
            if (playing) {
                capture();
                state.edit().putLong("position", position).apply();
                if (SystemClock.elapsedRealtime() - lastPush > 60000) upload();
            }
            handler.postDelayed(this, 3000);
        }
    };

    private void releaseMedia() {
        if (media != null) {
            media.release();
            media = null;
        }
    }

    private static String reason(Exception e) {
        String msg = e.getMessage();
        return msg == null ? e.getClass().getSimpleName() : msg;
    }

    private void fail(Exception e) {
        ++generation;
        waiting = false;
        playing = false;
        resumeOnFocus = false;
        releaseMedia();
        manager.abandonAudioFocusRequest(focus);
        report(getString(R.string.st_playback_error), reason(e));
    }

    private void report(String label, String error) {
        status = label;
        handler.removeCallbacks(stopIdle);
        if (!playing && !waiting && !destroyed) handler.postDelayed(stopIdle, 300000);
        SharedPreferences.Editor edit = state.edit()
                .putBoolean("playing", playing)
                .putBoolean("waiting", waiting)
                .putLong("position", position)
                .putInt("track", track)
                .putInt("tracks", files == null ? 0 : files.length)
                .putFloat("speed", speed)
                .putString("status", label)
                .putString("error", error);
        if (book != null) edit.putString("id", book.id).putString("title", book.title);
        edit.apply();
        session.setPlaybackState(new PlaybackState.Builder()
                .setActions(PlaybackState.ACTION_PLAY_PAUSE
                        | PlaybackState.ACTION_PLAY
                        | PlaybackState.ACTION_PAUSE
                        | PlaybackState.ACTION_SEEK_TO
                        | PlaybackState.ACTION_REWIND
                        | PlaybackState.ACTION_FAST_FORWARD
                        | PlaybackState.ACTION_SKIP_TO_PREVIOUS
                        | PlaybackState.ACTION_SKIP_TO_NEXT
                        | PlaybackState.ACTION_STOP)
                .setState(playing ? PlaybackState.STATE_PLAYING
                        : waiting ? PlaybackState.STATE_BUFFERING
                        : PlaybackState.STATE_PAUSED,
                        position, playing ? speed : 0f)
                .build());
        if (book != null) {
            MediaMetadata.Builder meta = new MediaMetadata.Builder()
                    .putString(MediaMetadata.METADATA_KEY_TITLE, book.title)
                    .putString(MediaMetadata.METADATA_KEY_ARTIST, files == null
                            ? ""
                            : getString(R.string.track_of, track + 1, files.length));
            if (media != null) meta.putLong(MediaMetadata.METADATA_KEY_DURATION, media.getDuration());
            session.setMetadata(meta.build());
        }
        if (!destroyed) {
            ((NotificationManager) getSystemService(NOTIFICATION_SERVICE)).notify(NOTICE, notification());
        }
    }

    private Notification notification() {
        Intent toggle = new Intent(this, Player.class).setAction(TOGGLE);
        PendingIntent action = PendingIntent.getForegroundService(this, 41, toggle, PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder n = new Notification.Builder(this, "playback")
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setContentTitle(book == null ? getString(R.string.app_name) : book.title)
                .setContentText(status)
                .setOnlyAlertOnce(true)
                .setOngoing(playing || waiting)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .addAction(new Notification.Action.Builder(
                        playing ? android.R.drawable.ic_media_pause : android.R.drawable.ic_media_play,
                        getString(playing ? R.string.pause : R.string.play), action).build())
                .setStyle(new Notification.MediaStyle()
                        .setMediaSession(session.getSessionToken())
                        .setShowActionsInCompactView(0));
        Intent open = getPackageManager().getLaunchIntentForPackage(getPackageName());
        if (open != null) n.setContentIntent(PendingIntent.getActivity(this, 1, open, PendingIntent.FLAG_IMMUTABLE));
        return n.build();
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public void onDestroy() {
        destroyed = true;
        handler.removeCallbacks(tick);
        handler.removeCallbacks(stopIdle);
        pause(false);
        releaseMedia();
        unregisterReceiver(headphones);
        session.release();
        network.shutdown();
        stopForeground(STOP_FOREGROUND_REMOVE);
        super.onDestroy();
    }
}
