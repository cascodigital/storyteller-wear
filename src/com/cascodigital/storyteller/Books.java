package com.cascodigital.storyteller;

import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteStatement;
import android.net.Uri;
import android.util.Log;
import android.util.Xml;
import org.json.*;
import org.xmlpull.v1.XmlPullParser;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.zip.*;

/** Storyteller 2.x readaloud client, SMIL media-overlay indexer, and Readium sentence locator sync. */
public final class Books {
    private static final String TAG = "StoryBooks";

    public static final class Book {
        public final String id, title;
        public long bytes;
        public boolean downloaded;
        public Book(String id, String title) {
            this.id = UUID.fromString(id).toString();
            this.title = title;
        }
    }

    public static final class Pos {
        public final int track, ms;
        public final long timestamp;
        public Pos(int track, int ms, long timestamp) {
            this.track = track;
            this.ms = ms;
            this.timestamp = timestamp;
        }
    }

    public static final class Audio {
        public final String[] files;
        Audio(String[] files) { this.files = files; }
    }

    public interface Progress { void update(int percent); }
    public interface CancelCheck { boolean isCancelled(); }

    public static final class Conflict extends IOException {
        public Conflict(String msg) { super(msg); }
    }

    public static final class Cancelled extends IOException {
        public Cancelled() { super("Cancelled"); }
    }

    private final Context app;
    private final File library;
    private final SharedPreferences prefs;

    public Books(Context c) {
        app = c.getApplicationContext();
        library = app.getDir("library", Context.MODE_PRIVATE);
        prefs = app.getSharedPreferences("story", Context.MODE_PRIVATE);
    }

    public static String normalizeServer(String raw) throws IOException {
        if (raw == null) return "";
        String s = raw.trim().replaceAll("/+$", "");
        if (s.isEmpty()) return "";
        if (!s.startsWith("http://") && !s.startsWith("https://")) {
            s = "http://" + s;
        }
        URL u = new URL(s);
        String proto = u.getProtocol();
        if ((!"http".equals(proto) && !"https".equals(proto)) || u.getHost() == null || u.getHost().isEmpty()) {
            throw new IOException("Invalid server URL");
        }
        return s;
    }

    private HttpURLConnection request(String path) throws IOException {
        String server = prefs.getString("server", "").replaceAll("/+$", "");
        if (server.isEmpty()) throw new IOException(app.getString(R.string.err_server_required));
        String token = prefs.getString("token", "");
        if (token.isEmpty()) throw new IOException(app.getString(R.string.err_login_required));
        HttpURLConnection c = (HttpURLConnection) new URL(server + path).openConnection();
        c.setInstanceFollowRedirects(false);
        c.setConnectTimeout(8000);
        c.setReadTimeout(45000);
        c.setRequestProperty("Authorization", "Bearer " + token);
        return c;
    }

    private void check(HttpURLConnection c) throws IOException {
        int status = c.getResponseCode();
        if (status == 409) throw new Conflict(app.getString(R.string.err_conflict));
        if (status < 200 || status >= 300) throw new IOException("HTTP " + status);
    }

    private String readJson(HttpURLConnection c) throws IOException {
        check(c);
        try (InputStream in = c.getInputStream(); ByteArrayOutputStream bytes = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) {
                if (bytes.size() + n > 16 * 1024 * 1024) throw new IOException("Response too large");
                bytes.write(buf, 0, n);
            }
            return bytes.toString("UTF-8");
        }
    }

    public List<Book> list() throws Exception {
        HttpURLConnection c = request("/api/v2/books");
        try {
            JSONArray books = new JSONArray(readJson(c));
            List<Book> result = new ArrayList<>();
            for (int i = 0; i < books.length(); i++) {
                JSONObject item = books.getJSONObject(i), ra = item.optJSONObject("readaloud");
                if (ra == null || ra.optBoolean("missing") || !"ALIGNED".equals(ra.optString("status"))) continue;
                Book b = new Book(item.getString("uuid"), item.getString("title"));
                b.bytes = ra.optLong("fileSize", 0);
                result.add(b);
            }
            Collections.sort(result, (a, b) -> a.title.compareToIgnoreCase(b.title));
            return result;
        } finally {
            c.disconnect();
        }
    }

    private static String api(Book b) { return "/api/v2/books/" + b.id; }
    private File dir(Book b) { return new File(library, b.id); }
    private static File index(File dir) { return new File(dir, "sentences.db"); }

    private SQLiteDatabase readable(Book b) {
        return SQLiteDatabase.openDatabase(index(dir(b)).getPath(), null, SQLiteDatabase.OPEN_READONLY);
    }

    public List<Book> local() {
        List<Book> result = new ArrayList<>();
        File[] dirs = library.listFiles();
        if (dirs != null) for (File d : dirs) {
            if (d.getName().startsWith(".") || !index(d).isFile()) continue;
            try (SQLiteDatabase db = SQLiteDatabase.openDatabase(index(d).getPath(), null, SQLiteDatabase.OPEN_READONLY);
                 Cursor c = db.rawQuery("SELECT title FROM metadata", null)) {
                if (c.moveToFirst()) {
                    Book b = new Book(d.getName(), c.getString(0));
                    b.downloaded = true;
                    b.bytes = dirBytes(d);
                    result.add(b);
                }
            }
        }
        Collections.sort(result, (a, b) -> a.title.compareToIgnoreCase(b.title));
        return result;
    }

    private static long dirBytes(File f) {
        long sum = 0;
        File[] children = f.listFiles();
        if (children != null) for (File c : children) sum += c.isDirectory() ? dirBytes(c) : c.length();
        return sum;
    }

    public long freeBytes() { return library.getUsableSpace(); }
    public long localBytes(Book b) { File d = dir(b); return index(d).isFile() ? dirBytes(d) : 0L; }

    public int trackCount(Book b) {
        File idx = index(dir(b));
        if (!idx.isFile()) return 0;
        try (SQLiteDatabase db = SQLiteDatabase.openDatabase(idx.getPath(), null, SQLiteDatabase.OPEN_READONLY);
             Cursor c = db.rawQuery("SELECT count(*) FROM tracks", null)) {
            return c.moveToFirst() ? c.getInt(0) : 0;
        } catch (Exception e) {
            return 0;
        }
    }

    public void delete(Context c, Book b) throws IOException {
        synchronized (Books.class) {
            if (ACTIVE.contains(b.id)) throw new IOException("Download in progress");
        }
        File d = dir(b), part = new File(library, "." + b.id + ".part");
        cleanup(part);
        cleanup(d);
        if (d.exists()) throw new IOException("Could not remove book files");
        c.deleteSharedPreferences("progress-" + b.id);
        SharedPreferences dl = c.getSharedPreferences("downloads", Context.MODE_PRIVATE);
        if (b.id.equals(dl.getString("id", ""))) dl.edit().clear().apply();
    }

    private static void cleanup(File f) {
        File[] children = f.listFiles();
        if (children != null) for (File child : children) cleanup(child);
        if (f.exists() && !f.delete()) Log.w(TAG, "Failed to remove " + f.getName());
    }

    private void room(File dir, long required) throws IOException {
        if (dir.getUsableSpace() - 32L * 1024 * 1024 < required) {
            throw new IOException(app.getString(R.string.err_no_space));
        }
    }

    private static void throwIfCancelled(CancelCheck cancel) throws Cancelled {
        if (cancel != null && cancel.isCancelled()) throw new Cancelled();
    }

    public void download(Book b, Progress progress, CancelCheck cancel) throws Exception {
        File dest = dir(b);
        if (index(dest).exists()) return;
        File stage = new File(library, "." + b.id + ".part");
        synchronized (Books.class) {
            if (!ACTIVE.add(b.id)) throw new IOException("Download already active");
        }
        try {
            cleanup(stage);
            if (!stage.mkdir()) throw new IOException("Failed to create staging directory");
            File archive = new File(stage, "readaloud.epub");
            HttpURLConnection c = request(api(b) + "/files?format=readaloud");
            try {
                check(c);
                long size = c.getContentLengthLong();
                if (size <= 0) size = b.bytes;
                if (size > 0) room(stage, size);
                try (InputStream in = c.getInputStream();
                     OutputStream out = new BufferedOutputStream(new FileOutputStream(archive))) {
                    byte[] buf = new byte[65536];
                    long total = 0;
                    int n, last = -2;
                    while ((n = in.read(buf)) != -1) {
                        throwIfCancelled(cancel);
                        out.write(buf, 0, n);
                        total += n;
                        int pct = size <= 0 ? -1 : (int) Math.min(84, total * 84 / size);
                        if (progress != null && pct != last) {
                            progress.update(pct);
                            last = pct;
                        }
                    }
                    throwIfCancelled(cancel);
                    if (size > 0 && size != total) throw new IOException("Incomplete download");
                }
            } finally {
                c.disconnect();
            }
            try (ZipFile zip = new ZipFile(archive);
                 SQLiteDatabase db = SQLiteDatabase.openOrCreateDatabase(index(stage), null)) {
                db.beginTransaction();
                try {
                    build(zip, db, stage, b, progress, cancel);
                    db.setTransactionSuccessful();
                } finally {
                    db.endTransaction();
                }
            }
            throwIfCancelled(cancel);
            if (!archive.delete() || !stage.renameTo(dest)) throw new IOException("Failed to commit book archive");
            if (progress != null) progress.update(100);
        } finally {
            cleanup(stage);
            synchronized (Books.class) { ACTIVE.remove(b.id); }
        }
    }

    private static final Set<String> ACTIVE = new HashSet<>();
    private static String attr(XmlPullParser x, String key) { return x.getAttributeValue(null, key); }
    private interface XmlEvent { void start(XmlPullParser x) throws Exception; }

    private static void parse(ZipFile z, String path, XmlEvent event) throws Exception {
        ZipEntry e = z.getEntry(path);
        if (e == null || e.getSize() > 64L * 1024 * 1024) throw new IOException("Invalid XML entry: " + path);
        try (InputStream in = z.getInputStream(e)) {
            XmlPullParser x = Xml.newPullParser();
            x.setInput(in, null);
            for (int t = x.getEventType(); t != XmlPullParser.END_DOCUMENT; t = x.next()) {
                if (t == XmlPullParser.START_TAG) event.start(x);
            }
        }
    }

    /** Resolves relative ZIP paths inside an EPUB container safely without path traversal. */
    private static String resolve(String base, String relative) throws IOException {
        if (relative == null) throw new IOException("Empty EPUB reference");
        String decoded = Uri.decode(relative);
        String joined = decoded.startsWith("/") ? decoded : base.substring(0, base.lastIndexOf('/') + 1) + decoded;
        Deque<String> parts = new ArrayDeque<>();
        for (String p : joined.split("/")) {
            if (p.isEmpty() || p.equals(".")) continue;
            if (p.equals("..")) {
                if (parts.isEmpty()) throw new IOException("Invalid EPUB relative path");
                parts.removeLast();
            } else {
                parts.addLast(p);
            }
        }
        return String.join("/", parts);
    }

    private static int millis(String value) throws IOException {
        String t = value.trim().replaceFirst("^npt=", "");
        double sec = 0;
        if (t.endsWith("ms")) sec = Double.parseDouble(t.substring(0, t.length() - 2)) / 1000;
        else if (t.endsWith("min")) sec = Double.parseDouble(t.substring(0, t.length() - 3)) * 60;
        else if (t.endsWith("h")) sec = Double.parseDouble(t.substring(0, t.length() - 1)) * 3600;
        else for (String part : t.replaceFirst("s$", "").split(":")) sec = sec * 60 + Double.parseDouble(part);
        if (!Double.isFinite(sec) || sec < 0 || sec > Integer.MAX_VALUE / 1000.) throw new IOException("Invalid SMIL clip timestamp");
        return (int) Math.round(sec * 1000);
    }

    private void build(ZipFile zip, SQLiteDatabase db, File stage, Book b, Progress progress, CancelCheck cancel) throws Exception {
        String[] root = { null };
        parse(zip, "META-INF/container.xml", x -> {
            if ("rootfile".equals(x.getName()) && root[0] == null) root[0] = attr(x, "full-path");
        });
        if (root[0] == null) throw new IOException("Missing OPF package in EPUB");
        Map<String, String> paths = new HashMap<>(), overlays = new HashMap<>();
        List<String> spine = new ArrayList<>();
        parse(zip, root[0], x -> {
            if ("item".equals(x.getName())) {
                String id = attr(x, "id");
                paths.put(id, resolve(root[0], attr(x, "href")));
                overlays.put(id, attr(x, "media-overlay"));
            } else if ("itemref".equals(x.getName())) {
                spine.add(attr(x, "idref"));
            }
        });
        db.execSQL("CREATE TABLE metadata(title TEXT,pages INTEGER)");
        db.execSQL("CREATE TABLE tracks(n INTEGER PRIMARY KEY,path TEXT)");
        db.execSQL("CREATE TABLE chapters(href TEXT PRIMARY KEY,firstpage INTEGER,pages INTEGER)");
        db.execSQL("CREATE TABLE clips(track INTEGER,ms INTEGER,untilms INTEGER,href TEXT,fragment TEXT,matched INTEGER)");
        LinkedHashMap<String, Integer> tracks = new LinkedHashMap<>();
        int pages = 0;
        Set<String> processed = new HashSet<>();
        try (SQLiteStatement insert = db.compileStatement("INSERT INTO clips VALUES(?,?,?,?,?,?)")) {
            for (String id : spine) {
                throwIfCancelled(cancel);
                String href = paths.get(id);
                ZipEntry text = href == null ? null : zip.getEntry(href);
                if (text == null) continue;
                int chapterPages = (int) Math.max(1, (text.getSize() + 1023) / 1024);
                db.execSQL("INSERT OR IGNORE INTO chapters VALUES(?,?,?)", new Object[]{ href, pages, chapterPages });
                pages += chapterPages;
                String smil = paths.get(overlays.get(id));
                if (smil == null || !processed.add(smil)) continue;
                String[] currentText = { null };
                boolean[] matched = { true };
                parse(zip, smil, x -> {
                    switch (x.getName()) {
                        case "par":
                            currentText[0] = null;
                            matched[0] = !"storyteller:audio-only".equals(x.getAttributeValue("http://www.idpf.org/2007/ops", "type"));
                            break;
                        case "text":
                            currentText[0] = attr(x, "src");
                            break;
                        case "audio":
                            if (currentText[0] == null) break;
                            String src = resolve(smil, attr(x, "src"));
                            Integer track = tracks.get(src);
                            if (track == null) {
                                track = tracks.size();
                                tracks.put(src, track);
                            }
                            String[] ref = currentText[0].split("#", 2);
                            insert.bindLong(1, track);
                            insert.bindLong(2, millis(attr(x, "clipBegin")));
                            insert.bindLong(3, millis(attr(x, "clipEnd")));
                            insert.bindString(4, resolve(smil, ref[0]));
                            insert.bindString(5, ref.length > 1 ? Uri.decode(ref[1]) : "");
                            insert.bindLong(6, matched[0] ? 1 : 0);
                            insert.executeInsert();
                            break;
                    }
                });
            }
        }
        if (tracks.isEmpty()) throw new IOException("Book contains no synchronized audio overlays");
        db.execSQL("INSERT INTO metadata VALUES(?,?)", new Object[]{ b.title, pages });
        db.execSQL("CREATE INDEX by_time ON clips(track,ms)");
        db.execSQL("CREATE INDEX by_fragment ON clips(href,fragment)");
        db.execSQL("CREATE INDEX by_chapter ON clips(href,track,ms)");
        for (Map.Entry<String, Integer> item : tracks.entrySet()) {
            throwIfCancelled(cancel);
            String src = item.getKey();
            ZipEntry e = zip.getEntry(src);
            if (e == null) throw new IOException("Missing audio track in EPUB");
            room(stage, e.getSize());
            int number = item.getValue();
            String name = "audio-" + number + ".media";
            if (progress != null) progress.update(85 + number * 14 / tracks.size());
            try (InputStream in = zip.getInputStream(e);
                 OutputStream out = new BufferedOutputStream(new FileOutputStream(new File(stage, name)))) {
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) != -1) {
                    throwIfCancelled(cancel);
                    out.write(buf, 0, n);
                }
            }
            db.execSQL("INSERT INTO tracks VALUES(?,?)", new Object[]{ number, name });
        }
    }

    public Audio open(Book b) {
        ArrayList<String> tracks = new ArrayList<>();
        try (SQLiteDatabase db = readable(b);
             Cursor c = db.rawQuery("SELECT path FROM tracks ORDER BY n", null)) {
            while (c.moveToNext()) tracks.add(new File(dir(b), c.getString(0)).getPath());
        }
        return new Audio(tracks.toArray(new String[0]));
    }

    private static Pos lookup(SQLiteDatabase db, String sql, String[] args, long timestamp) {
        try (Cursor c = db.rawQuery(sql, args)) {
            return c.moveToFirst() ? new Pos(c.getInt(0), c.getInt(1), timestamp) : null;
        }
    }

    public Pos pull(Book b) throws Exception {
        HttpURLConnection c = request(api(b) + "/positions");
        JSONObject data;
        try {
            if (c.getResponseCode() == 404) return null;
            data = new JSONObject(readJson(c));
        } finally {
            c.disconnect();
        }
        JSONObject locator = data.optJSONObject("locator");
        if (locator == null) return null;
        JSONObject locations = locator.getJSONObject("locations");
        String href = resolve("", locator.optString("href").split("#", 2)[0]);
        long stamp = data.getLong("timestamp");
        try (SQLiteDatabase db = readable(b)) {
            JSONArray fragments = locations.optJSONArray("fragments");
            if (fragments != null) for (int i = 0; i < fragments.length(); i++) {
                String f = fragments.optString(i);
                Pos p = lookup(db, "SELECT track,ms FROM clips WHERE href=? AND fragment=? ORDER BY matched DESC,track,ms LIMIT 1",
                        new String[]{ href, f }, stamp);
                if (p != null) return p;
            }
            double fraction = Math.max(0, Math.min(1, locations.optDouble("progression", 0)));
            try (Cursor count = db.rawQuery("SELECT count(*) FROM clips WHERE href=?", new String[]{ href })) {
                count.moveToFirst();
                int n = count.getInt(0);
                if (n > 0) {
                    return lookup(db, "SELECT track,ms FROM clips WHERE href=? ORDER BY track,ms LIMIT 1 OFFSET ?",
                            new String[]{ href, "" + Math.min(n - 1, (int) (n * fraction)) }, stamp);
                }
            }
            double total = locations.optDouble("totalProgression", Double.NaN);
            if (!Double.isFinite(total)) throw new IOException("No matching audio position");
            return lookup(db, "SELECT track,ms FROM clips JOIN chapters USING(href) ORDER BY ABS(firstpage-(SELECT pages FROM metadata)*?),track,ms LIMIT 1",
                    new String[]{ "" + Math.max(0, Math.min(1, total)) }, stamp);
        }
    }

    public void push(Book b, Pos pos) throws Exception {
        JSONObject locator;
        try (SQLiteDatabase db = readable(b)) {
            String track = Integer.toString(pos.track);
            String sql = "SELECT href,fragment,ms FROM clips WHERE track=? AND ms<=? ORDER BY ms DESC LIMIT 1";
            String href, fragment;
            int ms;
            try (Cursor c = db.rawQuery(sql, new String[]{ track, "" + Math.max(0, pos.ms) })) {
                if (c.moveToFirst()) {
                    href = c.getString(0);
                    fragment = c.getString(1);
                    ms = c.getInt(2);
                } else try (Cursor first = db.rawQuery("SELECT href,fragment,ms FROM clips WHERE track=? ORDER BY ms LIMIT 1",
                        new String[]{ track })) {
                    if (!first.moveToFirst()) throw new IOException("Track has no aligned clips");
                    href = first.getString(0);
                    fragment = first.getString(1);
                    ms = first.getInt(2);
                }
            }
            String stats = "SELECT firstpage,pages,(SELECT pages FROM metadata)," +
                    "(SELECT count(*) FROM clips WHERE href=? AND (track<? OR (track=? AND ms<?)))," +
                    "(SELECT count(*) FROM clips WHERE href=?) FROM chapters WHERE href=?";
            try (Cursor c = db.rawQuery(stats, new String[]{ href, track, track, "" + ms, href, href })) {
                if (!c.moveToFirst()) throw new IOException("Missing chapter metadata");
                double chapter = c.getDouble(3) / Math.max(1, c.getDouble(4));
                double page = c.getDouble(0) + chapter * c.getDouble(1);
                JSONObject locations = new JSONObject()
                        .put("progression", chapter)
                        .put("totalProgression", page / c.getDouble(2))
                        .put("position", (int) page + 1);
                if (!fragment.isEmpty()) {
                    locations.put("fragments", new JSONArray().put(fragment)).put("cssSelector", "#" + fragment);
                }
                locator = new JSONObject()
                        .put("href", href)
                        .put("type", "application/xhtml+xml")
                        .put("locations", locations);
            }
        }
        HttpURLConnection c = request(api(b) + "/positions");
        try {
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            byte[] data = new JSONObject().put("locator", locator).put("timestamp", pos.timestamp)
                    .toString().getBytes(StandardCharsets.UTF_8);
            c.setFixedLengthStreamingMode(data.length);
            try (OutputStream out = c.getOutputStream()) { out.write(data); }
            check(c);
        } finally {
            c.disconnect();
        }
    }
}
