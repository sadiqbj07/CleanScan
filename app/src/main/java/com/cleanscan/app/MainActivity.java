
package com.cleanscan.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.format.Formatter;
import android.view.View;
import android.view.ViewGroup;
import android.widget.*;
import android.os.Bundle;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.*;

public class MainActivity extends Activity {

    static class Item {
        File file; String category; long size; boolean checked;
        Item(File f, String c, long s, boolean ch) { file = f; category = c; size = s; checked = ch; }
    }

    static final String EMPTY_DIR = "Empty folder", EMPTY_FILE = "Empty file", TEMP = "Temp/backup/log file",
            CACHE = "Cache/thumbnails", APK = "APK installer", LARGE = "Large file (100MB+)",
            DUP = "Duplicate", CORRUPT = "Unreadable image";
    static final Set<String> TEMP_EXT = new HashSet<>(Arrays.asList(
            "tmp", "temp", "bak", "old", "log", "dmp", "chk", "crdownload", "part", "partial", "swp", "thumbdata", "~"));
    static final Set<String> IMG_EXT = new HashSet<>(Arrays.asList("jpg", "jpeg", "png", "webp", "gif", "bmp"));

    final Handler ui = new Handler(Looper.getMainLooper());
    final List<Item> items = new ArrayList<>();
    volatile boolean busy = false;
    TextView status, summary;
    Button scanBtn, deleteBtn, selAllBtn;
    ListView list;
    ItemAdapter adapter;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(24, 24, 24, 24);

        scanBtn = new Button(this); scanBtn.setText("Scan phone");
        status = new TextView(this); status.setText("Tap Scan. Nothing is deleted until you confirm.");
        summary = new TextView(this);
        LinearLayout row = new LinearLayout(this);
        selAllBtn = new Button(this); selAllBtn.setText("Select all / none");
        deleteBtn = new Button(this); deleteBtn.setText("Delete selected");
        row.addView(selAllBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        row.addView(deleteBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        list = new ListView(this);
        adapter = new ItemAdapter();
        list.setAdapter(adapter);

        root.addView(scanBtn); root.addView(status); root.addView(summary); root.addView(row);
        root.addView(list, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        setContentView(root);

        scanBtn.setOnClickListener(v -> startScan());
        selAllBtn.setOnClickListener(v -> {
            boolean any = false;
            for (Item i : items) if (i.checked) { any = true; break; }
            for (Item i : items) i.checked = !any;
            refresh();
        });
        deleteBtn.setOnClickListener(v -> confirmDelete());
    }

    boolean hasAccess() {
        if (Build.VERSION.SDK_INT >= 30) return Environment.isExternalStorageManager();
        return checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED;
    }

    void requestAccess() {
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                startActivity(new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        Uri.parse("package:" + getPackageName())));
            } catch (Exception e) {
                startActivity(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
            }
        } else {
            requestPermissions(new String[]{
                    android.Manifest.permission.READ_EXTERNAL_STORAGE,
                    android.Manifest.permission.WRITE_EXTERNAL_STORAGE}, 1);
        }
    }

    void startScan() {
        if (busy) return;
        if (!hasAccess()) {
            Toast.makeText(this, "Allow file access, then tap Scan again", Toast.LENGTH_LONG).show();
            requestAccess();
            return;
        }
        busy = true;
        items.clear(); refresh();
        scanBtn.setEnabled(false);
        new Thread(() -> {
            try { scan(); } catch (Throwable t) { post("Scan error: " + t); }
            ui.post(() -> {
                busy = false; scanBtn.setEnabled(true);
                status.setText("Scan finished: " + items.size() + " items found. Review before deleting.");
                refresh();
            });
        }).start();
    }

    void post(String s) { ui.post(() -> status.setText(s)); }

    long counter = 0;
    Set<String> flagged;
    Map<Long, List<File>> bySize;

    void scan() {
        flagged = new HashSet<>();
        bySize = new HashMap<>();
        counter = 0;
        File root = Environment.getExternalStorageDirectory();
        walk(root, root);
        post("Looking for duplicates...");
        findDuplicates();
        ui.post(() -> {
            Collections.sort(items, (a, c) -> {
                int k = a.category.compareTo(c.category);
                return k != 0 ? k : Long.compare(c.size, a.size);
            });
        });
        try { Thread.sleep(50); } catch (InterruptedException ignored) {}
    }

    void add(Item it) {
        flagged.add(it.file.getAbsolutePath());
        synchronized (items) { items.add(it); }
    }

    void walk(File dir, File root) {
        if (Thread.currentThread().isInterrupted()) return;
        File[] kids = dir.listFiles();
        if (kids == null) return;
        if (++counter % 200 == 0) post("Scanning: " + dir.getAbsolutePath());
        if (kids.length == 0 && !dir.equals(root)) {
            add(new Item(dir, EMPTY_DIR, 0, true));
            return;
        }
        for (File f : kids) {
            try {
                if (Files.isSymbolicLink(f.toPath())) continue;
            } catch (Exception e) { continue; }
            String name = f.getName();
            String lower = name.toLowerCase(Locale.ROOT);
            if (f.isDirectory()) {
                boolean isCache = lower.equals(".thumbnails") || lower.equals("thumbnails")
                        || lower.equals(".cache") || (lower.equals("cache") && f.getAbsolutePath().contains("/Android/data/"));
                if (isCache) {
                    long s = dirSize(f);
                    if (s > 0) add(new Item(f, CACHE, s, true));
                    else add(new Item(f, EMPTY_DIR, 0, true));
                } else walk(f, root);
                continue;
            }
            long len = f.length();
            String ext = lower.contains(".") ? lower.substring(lower.lastIndexOf('.') + 1) : "";
            if (len == 0) { add(new Item(f, EMPTY_FILE, 0, true)); continue; }
            if (TEMP_EXT.contains(ext) || lower.endsWith("~")) { add(new Item(f, TEMP, len, true)); continue; }
            if (ext.equals("apk")) { add(new Item(f, APK, len, false)); continue; }
            if (IMG_EXT.contains(ext)) {
                BitmapFactory.Options o = new BitmapFactory.Options();
                o.inJustDecodeBounds = true;
                try { BitmapFactory.decodeFile(f.getAbsolutePath(), o); } catch (Throwable ignored) {}
                if (o.outWidth <= 0 || o.outHeight <= 0) { add(new Item(f, CORRUPT, len, false)); continue; }
            }
            if (len >= 100L * 1024 * 1024) { add(new Item(f, LARGE, len, false)); }
            else if (len >= 50 * 1024) {
                List<File> l = bySize.get(len);
                if (l == null) { l = new ArrayList<>(); bySize.put(len, l); }
                l.add(f);
            }
        }
    }

    long dirSize(File d) {
        long t = 0;
        File[] k = d.listFiles();
        if (k == null) return 0;
        for (File f : k) t += f.isDirectory() ? dirSize(f) : f.length();
        return t;
    }

    void findDuplicates() {
        for (Map.Entry<Long, List<File>> e : bySize.entrySet()) {
            if (e.getValue().size() < 2) continue;
            Map<String, File> seen = new HashMap<>();
            for (File f : e.getValue()) {
                String h = md5(f);
                if (h == null) continue;
                if (seen.containsKey(h)) add(new Item(f, DUP, e.getKey(), false));
                else seen.put(h, f);
            }
        }
    }

    String md5(File f) {
        try (InputStream in = new FileInputStream(f)) {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] buf = new byte[65536]; int n;
            while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
            StringBuilder sb = new StringBuilder();
            for (byte x : md.digest()) sb.append(String.format("%02x", x));
            return sb.toString();
        } catch (Exception ex) { return null; }
    }

    void confirmDelete() {
        if (busy) return;
        int n = 0; long total = 0;
        for (Item i : items) if (i.checked) { n++; total += i.size; }
        if (n == 0) { Toast.makeText(this, "Nothing selected", Toast.LENGTH_SHORT).show(); return; }
        new AlertDialog.Builder(this)
                .setTitle("Delete " + n + " items?")
                .setMessage("This frees about " + Formatter.formatFileSize(this, total)
                        + " and cannot be undone.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Delete", (d, w) -> doDelete())
                .show();
    }

    void doDelete() {
        busy = true; scanBtn.setEnabled(false);
        final List<Item> sel = new ArrayList<>();
        for (Item i : items) if (i.checked) sel.add(i);
        new Thread(() -> {
            long freed = 0; int ok = 0, fail = 0;
            final List<Item> removed = new ArrayList<>();
            for (Item i : sel) {
                if (deleteRec(i.file)) { ok++; freed += i.size; removed.add(i); } else fail++;
            }
            final long fr = freed; final int o = ok, f = fail;
            ui.post(() -> {
                items.removeAll(removed);
                busy = false; scanBtn.setEnabled(true);
                status.setText("Deleted " + o + " items, freed " + Formatter.formatFileSize(this, fr)
                        + (f > 0 ? " (" + f + " could not be deleted)" : ""));
                refresh();
            });
        }).start();
    }

    boolean deleteRec(File f) {
        if (f.isDirectory()) {
            File[] k = f.listFiles();
            if (k != null) for (File c : k) deleteRec(c);
        }
        return f.delete();
    }

    void refresh() {
        long total = 0, sel = 0;
        for (Item i : items) { total += i.size; if (i.checked) sel += i.size; }
        summary.setText(items.isEmpty() ? "" : "Found " + Formatter.formatFileSize(this, total)
                + " | Selected " + Formatter.formatFileSize(this, sel));
        adapter.notifyDataSetChanged();
    }

    class ItemAdapter extends BaseAdapter {
        public int getCount() { return items.size(); }
        public Object getItem(int p) { return items.get(p); }
        public long getItemId(int p) { return p; }
        public View getView(int p, View v, ViewGroup parent) {
            LinearLayout row;
            if (v == null) {
                row = new LinearLayout(MainActivity.this);
                row.setPadding(0, 12, 0, 12);
                CheckBox cb = new CheckBox(MainActivity.this);
                cb.setFocusable(false);
                cb.setClickable(false);
                TextView tv = new TextView(MainActivity.this);
                tv.setPadding(12, 0, 0, 0);
                row.addView(cb);
                row.addView(tv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
                v = row;
            }
            row = (LinearLayout) v;
            final Item it = items.get(p);
            CheckBox cb = (CheckBox) row.getChildAt(0);
            TextView tv = (TextView) row.getChildAt(1);
            cb.setChecked(it.checked);
            tv.setText(it.category + " - " + Formatter.formatFileSize(MainActivity.this, it.size)
                    + "\n" + it.file.getAbsolutePath());
            row.setOnClickListener(x -> { it.checked = !it.checked; refresh(); });
            return v;
        }
    }
}
