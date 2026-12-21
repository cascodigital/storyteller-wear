package com.cascodigital.storyteller;

import android.Manifest;
import android.app.*;
import android.content.*;
import android.content.pm.PackageManager;
import android.graphics.*;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.media.AudioManager;
import android.os.*;
import android.text.InputType;
import android.text.TextUtils;
import android.view.*;
import android.widget.*;
import org.json.JSONObject;
import java.io.*;
import java.net.*;
import java.util.*;
import java.util.concurrent.*;

/** Round-screen Wear OS UI for manual Storyteller readaloud selection, offline playback, and sentence sync. */
public class Main extends Activity {
    static final int PAPER = 0xfffff4e5, GOLD = 0xffffc477, MUTE = 0xffc3b9ad, TILE = 0xff302b26,
            LOCAL_TILE = 0xff273328, LOCAL_BADGE = 0xff9be0a5, DANGER_BG = 0xff3d2220, DANGER_FG = 0xffffb4ab;

    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final Handler handler = new Handler(Looper.getMainLooper());
    private Books library;
    private SharedPreferences config, player, downloads;
    private LinearLayout stack;
    private ScrollView scroll;
    private TextView status;
    private Button primary, syncBtn, speedBtn, deleteBtn;
    private Books.Book selected;
    private int selectedTracks;
    private long selectedLocalBytes;
    private boolean confirmDelete, deleting, cancellingDownload;
    private List<Books.Book> local = new ArrayList<>(), remote = new ArrayList<>();
    private String page = "", networkMessage = "";
    private boolean loading, available;

    private final Runnable resetConfirm = () -> {
        confirmDelete = false;
        if ("book".equals(page) && deleteBtn != null && !deleting) {
            deleteBtn.setText(deleteLabel());
        }
    };

    private final Runnable tick = new Runnable() {
        public void run() {
            if ("book".equals(page)) refreshBook();
            handler.postDelayed(this, 650);
        }
    };

    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
        config = getSharedPreferences("story", 0);
        player = getSharedPreferences("player", 0);
        downloads = getSharedPreferences("downloads", 0);
        library = new Books(this);
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{ Manifest.permission.POST_NOTIFICATIONS }, 100);
        }
        if (saved != null && saved.containsKey("id")) {
            Books.Book b = new Books.Book(saved.getString("id"), saved.getString("title"));
            b.bytes = saved.getLong("bytes", 0);
            detail(b);
        } else {
            home();
        }
    }

    @Override protected void onSaveInstanceState(Bundle s) {
        super.onSaveInstanceState(s);
        if ("book".equals(page) && selected != null) {
            s.putString("id", selected.id);
            s.putString("title", selected.title);
            s.putLong("bytes", selected.bytes);
        }
    }

    @Override protected void onResume() { super.onResume(); handler.post(tick); }
    @Override protected void onPause() {
        handler.removeCallbacks(tick);
        handler.removeCallbacks(resetConfirm);
        super.onPause();
    }
    @Override protected void onDestroy() { io.shutdown(); super.onDestroy(); }

    static String reason(Exception e) {
        String s = e.getMessage();
        return s == null ? e.getClass().getSimpleName() : s;
    }

    int dp(int n) { return Math.round(n * getResources().getDisplayMetrics().density); }

    static String fmtBytes(long b) {
        if (b <= 0) return "";
        if (b >= 1000L * 1024 * 1024) return String.format(Locale.ROOT, "%.1f GB", b / 1073741824.0);
        return String.format(Locale.ROOT, "%d MB", Math.max(1L, Math.round(b / 1048576.0)));
    }

    static String fmtSpeed(float s) {
        if (Math.abs(s - Math.round(s)) < 0.02f) return String.format(Locale.ROOT, "%.1f×", s);
        return String.format(Locale.ROOT, "%.2f×", s).replaceAll("0×$", "×");
    }

    void screen(String name) {
        page = name;
        confirmDelete = false;
        handler.removeCallbacks(resetConfirm);
        scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(0xff151311);
        scroll.setFocusable(true);
        scroll.setFocusableInTouchMode(true);
        stack = new LinearLayout(this);
        stack.setOrientation(LinearLayout.VERTICAL);
        stack.setGravity(Gravity.CENTER_HORIZONTAL);
        stack.setPadding(dp(22), dp(22), dp(22), dp(54));
        scroll.addView(stack);
        setContentView(scroll);
        scroll.requestFocus();
    }

    TextView label(String text, int size, int color, int maxLines) {
        TextView v = new TextView(this);
        v.setText(text);
        v.setGravity(Gravity.CENTER);
        v.setTextSize(size);
        v.setTextColor(color);
        v.setPadding(0, dp(2), 0, dp(2));
        if (maxLines > 0) {
            v.setMaxLines(maxLines);
            v.setEllipsize(TextUtils.TruncateAt.END);
        }
        stack.addView(v);
        return v;
    }

    void heading(String title, int size, int maxLines) {
        TextView h = label(title, size, PAPER, maxLines);
        h.setTypeface(Typeface.create("serif", Typeface.BOLD));
    }

    Button pill(String text, int bg, int fg, int minH, Runnable run) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextSize(13);
        b.setAllCaps(false);
        b.setTextColor(fg);
        b.setMinHeight(0);
        b.setMinimumHeight(dp(minH));
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setPadding(dp(10), dp(4), dp(10), dp(4));
        b.setMaxLines(2);
        b.setEllipsize(TextUtils.TruncateAt.END);
        GradientDrawable shape = new GradientDrawable();
        shape.setCornerRadius(dp(20));
        shape.setColor(bg);
        b.setBackground(new RippleDrawable(android.content.res.ColorStateList.valueOf(0x55888888), shape, null));
        b.setOnClickListener(v -> run.run());
        return b;
    }

    Button action(String text, boolean accent, Runnable run) {
        Button b = pill(text, accent ? GOLD : TILE, accent ? 0xff231a10 : PAPER, 38, run);
        if (accent) b.setTypeface(Typeface.DEFAULT_BOLD);
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-1, -2);
        p.setMargins(0, dp(5), 0, 0);
        stack.addView(b, p);
        return b;
    }

    void bookRow(Books.Book b, boolean isLocal) {
        String sz = fmtBytes(b.bytes);
        String baseTag = getString(isLocal ? R.string.tag_on_watch : R.string.tag_server);
        String tag = sz.isEmpty() ? baseTag : (baseTag + " · " + sz);

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(12), dp(7), dp(12), dp(7));
        GradientDrawable shape = new GradientDrawable();
        shape.setCornerRadius(dp(16));
        shape.setColor(isLocal ? LOCAL_TILE : TILE);
        if (isLocal) shape.setStroke(dp(1), 0x669be0a5);
        card.setBackground(new RippleDrawable(android.content.res.ColorStateList.valueOf(0x55888888), shape, null));
        card.setClickable(true);
        card.setFocusable(true);
        card.setOnClickListener(v -> detail(b));

        TextView t = new TextView(this);
        t.setText(b.title);
        t.setTextSize(13);
        t.setTextColor(PAPER);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setMaxLines(2);
        t.setEllipsize(TextUtils.TruncateAt.END);
        card.addView(t);

        TextView sub = new TextView(this);
        sub.setText(tag);
        sub.setTextSize(11);
        sub.setTextColor(isLocal ? LOCAL_BADGE : MUTE);
        sub.setMaxLines(1);
        card.addView(sub);

        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-1, -2);
        p.setMargins(0, dp(5), 0, 0);
        stack.addView(card, p);
    }

    void readLocal() {
        try { local = library.local(); } catch (Exception e) { networkMessage = reason(e); }
    }

    boolean hasSession() {
        return !config.getString("token", "").isEmpty() && !config.getString("server", "").isEmpty();
    }

    void home() {
        screen("home");
        heading(getString(R.string.app_name), 18, 1);
        readLocal();
        label(getString(R.string.library_summary, local.size(), fmtBytes(library.freeBytes())), 11, MUTE, 1);

        Map<String, Books.Book> localMap = new LinkedHashMap<>();
        for (Books.Book b : local) localMap.put(b.id, b);
        for (Books.Book b : local) bookRow(b, true);
        for (Books.Book b : remote) if (!localMap.containsKey(b.id)) bookRow(b, false);

        if (!networkMessage.isEmpty()) label(networkMessage, 12, MUTE, 2);
        if (!hasSession()) {
            action(getString(R.string.connect_server), true, this::login);
        } else {
            if (remote.isEmpty() && !loading && networkMessage.isEmpty()) fetch();
            else if (!loading) action(getString(R.string.refresh_catalog), false, this::fetch);
            if (loading) label(getString(R.string.loading_catalog), 12, MUTE, 1);
            action(getString(R.string.server_settings), false, this::login);
        }
    }

    void fetch() {
        if (loading) return;
        loading = true;
        io.execute(() -> {
            try {
                List<Books.Book> found = library.list();
                runOnUiThread(() -> {
                    remote = found;
                    networkMessage = found.isEmpty() ? getString(R.string.no_aligned_books) : "";
                    fetched();
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    networkMessage = getString(R.string.catalog_prefix, reason(e));
                    fetched();
                });
            }
        });
    }

    void fetched() {
        loading = false;
        if ("home".equals(page) && !isDestroyed()) home();
    }

    private String deleteLabel() {
        String sz = fmtBytes(selectedLocalBytes);
        return sz.isEmpty() ? getString(R.string.delete_watch) : getString(R.string.delete_with_size, sz);
    }

    private String downloadLabel(Books.Book b) {
        String sz = fmtBytes(b.bytes);
        return sz.isEmpty() ? getString(R.string.download_watch) : getString(R.string.download_with_size, sz);
    }

    void detail(Books.Book b) {
        selected = b;
        readLocal();
        available = false;
        cancellingDownload = false;
        selectedLocalBytes = 0;
        selectedTracks = 0;
        for (Books.Book l : local) {
            if (l.id.equals(b.id)) {
                available = true;
                selectedLocalBytes = l.bytes;
            }
        }
        if (available) selectedTracks = library.trackCount(b);

        screen("book");
        heading(b.title, 16, 2);
        status = label("", 12, MUTE, 2);
        primary = null;
        syncBtn = null;
        speedBtn = null;
        deleteBtn = null;

        if (available) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER);
            LinearLayout.LayoutParams rp = new LinearLayout.LayoutParams(-1, -2);
            rp.setMargins(0, dp(5), 0, 0);

            Button back = pill("-15s", TILE, PAPER, 40, () -> send(Player.BACK));
            primary = pill(getString(R.string.play), GOLD, 0xff231a10, 40, () ->
                    send((player.getBoolean("playing", false) || player.getBoolean("waiting", false)) && current()
                            ? Player.PAUSE : Player.PLAY));
            primary.setTypeface(Typeface.DEFAULT_BOLD);
            Button fwd = pill("+30s", TILE, PAPER, 40, () -> send(Player.FORWARD));

            LinearLayout.LayoutParams lp1 = new LinearLayout.LayoutParams(0, -2, 1f);
            LinearLayout.LayoutParams lp2 = new LinearLayout.LayoutParams(0, -2, 1.45f);
            lp2.setMargins(dp(5), 0, dp(5), 0);
            LinearLayout.LayoutParams lp3 = new LinearLayout.LayoutParams(0, -2, 1f);
            row.addView(back, lp1);
            row.addView(primary, lp2);
            row.addView(fwd, lp3);
            stack.addView(row, rp);

            LinearLayout subRow = new LinearLayout(this);
            subRow.setOrientation(LinearLayout.HORIZONTAL);
            subRow.setGravity(Gravity.CENTER);
            LinearLayout.LayoutParams srp = new LinearLayout.LayoutParams(-1, -2);
            srp.setMargins(0, dp(5), 0, 0);

            syncBtn = pill(getString(R.string.sync), TILE, PAPER, 38, () -> send(Player.SYNC));
            speedBtn = pill(fmtSpeed(player.getFloat("speed", 1.0f)), TILE, GOLD, 38, () -> {
                if (current()) {
                    send(Player.SPEED);
                } else {
                    float next = Player.nextSpeed(player.getFloat("speed", 1.0f));
                    player.edit().putFloat("speed", next).apply();
                    speedBtn.setText(fmtSpeed(next));
                }
            });
            LinearLayout.LayoutParams slp1 = new LinearLayout.LayoutParams(0, -2, 1.65f);
            LinearLayout.LayoutParams slp2 = new LinearLayout.LayoutParams(0, -2, 1f);
            slp2.setMargins(dp(5), 0, 0, 0);
            subRow.addView(syncBtn, slp1);
            subRow.addView(speedBtn, slp2);
            stack.addView(subRow, srp);

            action(getString(R.string.library), false, this::home);

            deleteBtn = pill(deleteLabel(), DANGER_BG, DANGER_FG, 38, this::onDeleteTap);
            LinearLayout.LayoutParams dpDel = new LinearLayout.LayoutParams(-1, -2);
            dpDel.setMargins(0, dp(5), 0, 0);
            stack.addView(deleteBtn, dpDel);
        } else {
            primary = action(downloadLabel(b), true, () -> {
                if (b.id.equals(Download.activeBook)) {
                    cancellingDownload = true;
                    primary.setEnabled(false);
                    primary.setText(getString(R.string.cancelling));
                    startService(new Intent(this, Download.class).setAction(Download.ACTION_CANCEL));
                } else if (Download.activeBook == null) {
                    cancellingDownload = false;
                    Intent i = new Intent(this, Download.class).putExtra("id", b.id).putExtra("title", b.title);
                    startForegroundService(i);
                }
            });
            action(getString(R.string.library), false, this::home);
        }
        refreshBook();
    }

    private void onDeleteTap() {
        if (deleting || selected == null) return;
        if (!confirmDelete) {
            confirmDelete = true;
            deleteBtn.setText(getString(R.string.confirm_delete));
            handler.removeCallbacks(resetConfirm);
            handler.postDelayed(resetConfirm, 4000);
            return;
        }
        handler.removeCallbacks(resetConfirm);
        confirmDelete = false;
        deleting = true;
        deleteBtn.setEnabled(false);
        deleteBtn.setText(getString(R.string.deleting));
        if (primary != null) primary.setEnabled(false);
        if (syncBtn != null) syncBtn.setEnabled(false);
        Books.Book target = selected;
        if (current()) {
            startForegroundService(new Intent(this, Player.class).setAction(Player.FORGET).putExtra("id", target.id));
        }
        handler.postDelayed(() -> io.execute(() -> {
            try {
                library.delete(this, target);
                long remoteBytes = 0;
                for (Books.Book r : remote) if (r.id.equals(target.id)) remoteBytes = r.bytes;
                Books.Book refreshed = new Books.Book(target.id, target.title);
                refreshed.bytes = remoteBytes;
                runOnUiThread(() -> {
                    deleting = false;
                    if (!isDestroyed() && "book".equals(page) && selected != null && selected.id.equals(target.id)) {
                        detail(refreshed);
                    }
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    deleting = false;
                    if (!isDestroyed() && deleteBtn != null) {
                        deleteBtn.setEnabled(true);
                        deleteBtn.setText(deleteLabel());
                        if (primary != null) primary.setEnabled(true);
                        if (syncBtn != null) syncBtn.setEnabled(true);
                        status.setText(getString(R.string.delete_failed, reason(e)));
                    }
                });
            }
        }), 180);
    }

    boolean current() { return selected != null && selected.id.equals(player.getString("id", "")); }

    void send(String cmd) {
        startForegroundService(new Intent(this, Player.class)
                .setAction(cmd)
                .putExtra("id", selected.id)
                .putExtra("title", selected.title));
    }

    void refreshBook() {
        if (selected == null || deleting) return;
        boolean same = selected.id.equals(downloads.getString("id", ""));
        if (!available) {
            String activeId = Download.activeBook;
            boolean thisDownloading = selected.id.equals(activeId);
            boolean otherDownloading = activeId != null && !thisDownloading;
            if (same && activeId == null && downloads.getInt("percent", -1) == 100) {
                readLocal();
                for (Books.Book b : local) if (b.id.equals(selected.id)) { detail(selected); return; }
            }
            if (!thisDownloading) cancellingDownload = false;
            if (primary != null) {
                if (thisDownloading) {
                    primary.setText(getString(cancellingDownload ? R.string.cancelling : R.string.cancel_download));
                    primary.setEnabled(!cancellingDownload);
                } else {
                    primary.setText(downloadLabel(selected));
                    primary.setEnabled(!otherDownloading);
                }
            }
            if (same && activeId == null && !downloads.getBoolean("done", true)) {
                status.setText(getString(R.string.download_interrupted));
                return;
            }
            String sz = fmtBytes(selected.bytes);
            String idle = sz.isEmpty() ? getString(R.string.on_server_ready) : getString(R.string.on_server_size, sz);
            status.setText(same ? downloads.getString("message", idle)
                    : (otherDownloading ? getString(R.string.other_downloading) : idle));
            return;
        }
        if (speedBtn != null) speedBtn.setText(fmtSpeed(player.getFloat("speed", 1.0f)));
        if (!current()) {
            SharedPreferences bm = getSharedPreferences("progress-" + selected.id, 0);
            long t = bm.getInt("position", 0) / 1000L;
            int tr = bm.getInt("track", 0);
            String sz = fmtBytes(selectedLocalBytes);
            String onWatch = getString(R.string.on_watch) + (sz.isEmpty() ? "" : " · " + sz);
            if (bm.getLong("stamp", 0) > 0) {
                String total = selectedTracks > 0 ? ("/" + selectedTracks) : "";
                status.setText(getString(R.string.track_time, 1 + tr, total, t / 60, t % 60) + "\n" + onWatch);
            } else {
                status.setText(onWatch);
            }
            if (primary != null) primary.setText(getString(R.string.play));
            return;
        }
        boolean playing = player.getBoolean("playing", false);
        boolean waiting = player.getBoolean("waiting", false);
        if (primary != null) primary.setText(playing ? getString(R.string.pause) : waiting ? "…" : getString(R.string.play));
        if (syncBtn != null) syncBtn.setEnabled(!waiting);
        long t = player.getLong("position", 0) / 1000;
        int tr = player.getInt("track", 0);
        int trTotal = player.getInt("tracks", selectedTracks);
        String total = trTotal > 0 ? ("/" + trTotal) : "";
        String msg = player.getString("error", "");
        if (msg.isEmpty()) msg = player.getString("status", "");
        status.setText(getString(R.string.track_time, 1 + tr, total, t / 60, t % 60) + (msg.isEmpty() ? "" : "\n" + msg));
    }

    void login() {
        screen("login");
        heading(getString(R.string.connect_heading), 17, 1);

        EditText srv = new EditText(this);
        srv.setSingleLine();
        srv.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        srv.setHint(getString(R.string.hint_server));
        srv.setText(config.getString("server", ""));
        srv.setTextColor(PAPER);
        srv.setHintTextColor(MUTE);
        stack.addView(srv, new LinearLayout.LayoutParams(-1, -2));

        EditText u = new EditText(this);
        u.setSingleLine();
        u.setHint(getString(R.string.hint_username));
        u.setText(config.getString("username", ""));
        u.setTextColor(PAPER);
        u.setHintTextColor(MUTE);
        stack.addView(u, new LinearLayout.LayoutParams(-1, -2));

        EditText p = new EditText(this);
        p.setSingleLine();
        p.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        p.setHint(getString(R.string.hint_password));
        p.setTextColor(PAPER);
        p.setHintTextColor(MUTE);
        stack.addView(p, new LinearLayout.LayoutParams(-1, -2));

        TextView message = label("", 12, MUTE, 2);
        Button submit = action(getString(R.string.sign_in), true, () -> {});
        submit.setOnClickListener(v -> {
            String rawServer = srv.getText().toString();
            String name = u.getText().toString().trim();
            String pass = p.getText().toString();
            submit.setEnabled(false);
            message.setText(getString(R.string.connecting));
            io.execute(() -> {
                try {
                    String server = Books.normalizeServer(rawServer);
                    if (server.isEmpty()) throw new IOException(getString(R.string.err_server_required));
                    String form = "username=" + URLEncoder.encode(name, "UTF-8")
                            + "&password=" + URLEncoder.encode(pass, "UTF-8");
                    HttpURLConnection c = (HttpURLConnection) new URL(server + "/api/token").openConnection();
                    try {
                        c.setConnectTimeout(10000);
                        c.setReadTimeout(15000);
                        c.setInstanceFollowRedirects(false);
                        c.setRequestMethod("POST");
                        c.setDoOutput(true);
                        c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
                        try (OutputStream out = c.getOutputStream()) { out.write(form.getBytes("UTF-8")); }
                        int code = c.getResponseCode();
                        if (code != 200) throw new IOException("HTTP " + code);
                        try (Scanner s = new Scanner(c.getInputStream(), "UTF-8").useDelimiter("\\A")) {
                            String token = new JSONObject(s.next()).getString("access_token");
                            config.edit()
                                    .putString("token", token)
                                    .putString("server", server)
                                    .putString("username", name)
                                    .apply();
                        }
                    } finally {
                        c.disconnect();
                    }
                    runOnUiThread(() -> {
                        networkMessage = "";
                        remote.clear();
                        home();
                    });
                } catch (Exception e) {
                    runOnUiThread(() -> {
                        message.setText(reason(e));
                        submit.setEnabled(true);
                    });
                }
            });
        });

        if (hasSession()) {
            Button out = pill(getString(R.string.sign_out), DANGER_BG, DANGER_FG, 38, () -> {
                config.edit().remove("token").apply();
                remote.clear();
                networkMessage = "";
                home();
            });
            LinearLayout.LayoutParams op = new LinearLayout.LayoutParams(-1, -2);
            op.setMargins(0, dp(5), 0, 0);
            stack.addView(out, op);
        }
        action(getString(R.string.cancel), false, this::home);
    }

    @Override public void onBackPressed() {
        if ("home".equals(page)) super.onBackPressed();
        else home();
    }

    @Override public boolean dispatchGenericMotionEvent(MotionEvent ev) {
        if ("book".equals(page) && available
                && ev.getAction() == MotionEvent.ACTION_SCROLL
                && ev.isFromSource(InputDevice.SOURCE_ROTARY_ENCODER)) {
            float v = -ev.getAxisValue(MotionEvent.AXIS_SCROLL);
            if (Math.abs(v) > 0.01f) {
                AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
                if (am != null) {
                    int steps = Math.max(1, Math.min(3, Math.round(Math.abs(v))));
                    int dir = v > 0 ? AudioManager.ADJUST_RAISE : AudioManager.ADJUST_LOWER;
                    for (int i = 0; i < steps; i++) {
                        am.adjustStreamVolume(AudioManager.STREAM_MUSIC, dir, AudioManager.FLAG_SHOW_UI);
                    }
                }
                return true;
            }
        }
        return super.dispatchGenericMotionEvent(ev);
    }
}
