package com.bhuvan.velora;

import android.content.Context;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/**
 * Your own keys and weather area, stored in private internal storage (filesDir/tmdb_key.txt, location.txt).
 * Automatically migrates and deletes legacy/CLI-pushed files from externalFilesDir so keys never stay
 * readable in shared app storage. Never in the APK.
 */
final class Keys {
    static final String TMDB = "tmdb_key.txt", LOCATION = "location.txt";
    /** A key check's answer: the service accepted it, turned it down, or couldn't be reached. */
    static final int OK = 0, REJECTED = 1, OFFLINE = 2;

    private Keys() { }

    private static File internalFile(Context c, String name) { return new File(c.getFilesDir(), name); }
    private static File legacyExternalFile(Context c, String name) {
        File ext = c.getExternalFilesDir(null);
        return ext == null ? null : new File(ext, name);
    }

    /** The file's text, trimmed, or null when it's missing or empty. Migrates legacy external files to internal storage. */
    static String read(Context c, String name) {
        File legacy = legacyExternalFile(c, name);
        if (legacy != null && legacy.isFile()) {
            String migrated = readFile(legacy);
            if (migrated != null) {
                write(c, name, migrated);
                return migrated;
            }
            //noinspection ResultOfMethodCallIgnored
            legacy.delete();
        }
        return readFile(internalFile(c, name));
    }

    private static String readFile(File f) {
        try (InputStream in = new FileInputStream(f)) {
            byte[] b = new byte[4096];
            int total = 0, n;
            while (total < b.length && (n = in.read(b, total, b.length - total)) != -1) total += n;
            String s = total > 0 ? new String(b, 0, total, StandardCharsets.UTF_8).trim() : "";
            return s.isEmpty() ? null : s;
        } catch (IOException e) {
            return null;
        }
    }

    /** Saves the text to private internal storage (or removes both internal and legacy copies when blank). */
    static boolean write(Context c, String name, String text) {
        File legacy = legacyExternalFile(c, name);
        File f = internalFile(c, name);
        if (text == null || text.trim().isEmpty()) {
            if (legacy != null && legacy.exists()) {
                //noinspection ResultOfMethodCallIgnored
                legacy.delete();
            }
            return !f.exists() || f.delete();
        }
        File tmp = new File(f.getPath() + ".tmp");
        try {
            try (OutputStream out = new FileOutputStream(tmp)) {
                out.write(text.trim().getBytes(StandardCharsets.UTF_8));
            }
            if (!tmp.renameTo(f)) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
                return false;
            }
        } catch (IOException e) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            return false;
        }
        if (legacy != null && legacy.exists()) {
            //noinspection ResultOfMethodCallIgnored
            legacy.delete();
        }
        return true;
    }

    /** "…3fb6": enough to tell keys apart, never the key. */
    static String masked(String key) {
        return key.length() <= 8 ? "set" : "…" + key.substring(key.length() - 4);
    }
}
