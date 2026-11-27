package com.jazzy.tidepool;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;

/**
 * SharedPreferences backed by a small JSON file that is re-read on every access, so two processes
 * (the panel and the ":tracker" service) always see each other's writes. Android's own
 * SharedPreferences caches per process and can't do that. Writes go to a temp file and are renamed
 * into place (TrackerStore.write), so a reader never sees half a file. For small, rarely written
 * state only (updater status, "is the panel open").
 */
final class FilePrefs implements SharedPreferences {
    final File file;
    final Context ctx;
    static final Object LOCK = new Object();

    FilePrefs(Context c, String name) { ctx = c.getApplicationContext(); file = new File(c.getFilesDir(), name + ".json"); }

    JSONObject read() {
        if (!file.exists()) return new JSONObject();
        try { return new JSONObject(new String(java.nio.file.Files.readAllBytes(file.toPath()), "UTF-8")); }
        catch (Exception e) { return new JSONObject(); }
    }

    @Override public Map<String, ?> getAll() {
        Map<String, Object> m = new HashMap<>();
        JSONObject o = read();
        for (Iterator<String> it = o.keys(); it.hasNext(); ) { String k = it.next(); m.put(k, o.opt(k)); }
        return m;
    }
    @Override public String getString(String k, String d) { JSONObject o = read(); return o.has(k) ? o.optString(k, d) : d; }
    @Override public Set<String> getStringSet(String k, Set<String> d) {
        JSONArray a = read().optJSONArray(k);
        if (a == null) return d;
        Set<String> s = new HashSet<>();
        for (int i = 0; i < a.length(); i++) s.add(a.optString(i));
        return s;
    }
    @Override public int getInt(String k, int d) { return read().optInt(k, d); }
    @Override public long getLong(String k, long d) { return read().optLong(k, d); }
    @Override public float getFloat(String k, float d) { return (float) read().optDouble(k, d); }
    @Override public boolean getBoolean(String k, boolean d) { return read().optBoolean(k, d); }
    @Override public boolean contains(String k) { return read().has(k); }
    @Override public void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) { }
    @Override public void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) { }

    @Override public Editor edit() {
        final Map<String, Object> puts = new HashMap<>();
        final Set<String> removes = new HashSet<>();
        final boolean[] clear = {false};
        return new Editor() {
            public Editor putString(String k, String v) { puts.put(k, v); return this; }
            public Editor putStringSet(String k, Set<String> v) { puts.put(k, new JSONArray(v)); return this; }
            public Editor putInt(String k, int v) { puts.put(k, v); return this; }
            public Editor putLong(String k, long v) { puts.put(k, v); return this; }
            public Editor putFloat(String k, float v) { puts.put(k, (double) v); return this; }
            public Editor putBoolean(String k, boolean v) { puts.put(k, v); return this; }
            public Editor remove(String k) { removes.add(k); return this; }
            public Editor clear() { clear[0] = true; return this; }
            public boolean commit() {
                synchronized (LOCK) {   // (same process; across processes the last writer wins, fine for this state)
                    JSONObject o = clear[0] ? new JSONObject() : read();
                    for (String k : removes) o.remove(k);
                    try { for (Map.Entry<String, Object> e : puts.entrySet()) o.put(e.getKey(), e.getValue()); }
                    catch (Exception ignored) { }
                    File tmp = new File(file.getPath() + ".tmp");
                    try (java.io.FileOutputStream out = new java.io.FileOutputStream(tmp)) { out.write(o.toString().getBytes("UTF-8")); }
                    catch (Exception e) { return false; }
                    return tmp.renameTo(file);
                }
            }
            public void apply() { commit(); }
        };
    }
}
