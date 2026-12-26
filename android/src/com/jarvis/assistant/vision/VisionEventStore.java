package com.jarvis.assistant.vision;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.RectF;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import com.jarvis.assistant.vision.VisionModels.VisionEvent;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * Private encrypted local storage for JARVIS Vision events and optional snapshots.
 * Uses Android Keystore AES-256-GCM; nothing leaves the device unless the owner exports it.
 */
public final class VisionEventStore {
    private static final String KEY_ALIAS = "jarvis_vision_aes_key_v1";
    private static final String ANDROID_KEYSTORE = "AndroidKeyStore";
    private static final int MAX_EVENTS = 150;

    private final File eventsFile;
    private final File snapDir;
    private final SecretKey secretKey;

    public VisionEventStore(Context context) {
        File base = new File(context.getFilesDir(), "vision_vault");
        if (!base.exists()) base.mkdirs();
        this.eventsFile = new File(base, "events.enc");
        this.snapDir = new File(base, "snapshots");
        if (!this.snapDir.exists()) this.snapDir.mkdirs();
        this.secretKey = getOrCreateKey();
    }

    private SecretKey getOrCreateKey() {
        try {
            KeyStore ks = KeyStore.getInstance(ANDROID_KEYSTORE);
            ks.load(null);
            if (!ks.containsAlias(KEY_ALIAS)) {
                KeyGenerator kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE);
                KeyGenParameterSpec spec = new KeyGenParameterSpec.Builder(
                    KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build();
                kg.init(spec);
                return kg.generateKey();
            }
            return ((KeyStore.SecretKeyEntry) ks.getEntry(KEY_ALIAS, null)).getSecretKey();
        } catch (Exception e) {
            return null;
        }
    }

    private byte[] encrypt(byte[] plain) throws Exception {
        if (secretKey == null) throw new IllegalStateException("Keystore key unavailable");
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, secretKey);
        byte[] iv = cipher.getIV();
        byte[] ct = cipher.doFinal(plain);
        byte[] out = new byte[1 + iv.length + ct.length];
        out[0] = (byte) iv.length;
        System.arraycopy(iv, 0, out, 1, iv.length);
        System.arraycopy(ct, 0, out, 1 + iv.length, ct.length);
        return out;
    }

    private byte[] decrypt(byte[] blob) throws Exception {
        if (secretKey == null) throw new IllegalStateException("Keystore key unavailable");
        if (blob == null || blob.length < 14) throw new IllegalArgumentException("Corrupt encrypted blob");
        int ivLen = blob[0] & 0xFF;
        byte[] iv = new byte[ivLen];
        byte[] ct = new byte[blob.length - 1 - ivLen];
        System.arraycopy(blob, 1, iv, 0, ivLen);
        System.arraycopy(blob, 1 + ivLen, ct, 0, ct.length);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, secretKey, new GCMParameterSpec(128, iv));
        return cipher.doFinal(ct);
    }

    public synchronized String saveEncryptedSnapshot(Bitmap frame, String eventId) {
        if (frame == null || frame.isRecycled() || secretKey == null) return "";
        try {
            int tw = Math.min(480, frame.getWidth());
            int th = Math.max(1, (int) (frame.getHeight() * (tw / (float) Math.max(1, frame.getWidth()))));
            Bitmap scaled = Bitmap.createScaledBitmap(frame, tw, th, true);
            ByteArrayOutputStream jpegOut = new ByteArrayOutputStream();
            scaled.compress(Bitmap.CompressFormat.JPEG, 76, jpegOut);
            if (scaled != frame) scaled.recycle();
            byte[] enc = encrypt(jpegOut.toByteArray());
            String fname = "snap_" + eventId.replaceAll("[^a-zA-Z0-9_-]", "") + ".enc";
            File target = new File(snapDir, fname);
            try (FileOutputStream fos = new FileOutputStream(target)) {
                fos.write(enc);
            }
            return fname;
        } catch (Exception e) {
            return "";
        }
    }

    public synchronized List<VisionEvent> loadAll(int retentionDays) {
        List<VisionEvent> list = new ArrayList<>();
        if (!eventsFile.exists() || secretKey == null) return list;
        try {
            byte[] blob = readFile(eventsFile);
            String jsonStr = new String(decrypt(blob), StandardCharsets.UTF_8);
            JSONArray arr = new JSONArray(jsonStr);
            long cutoff = retentionDays > 0 ? System.currentTimeMillis() - (retentionDays * 86_400_000L) : 0L;
            boolean pruned = false;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                long ts = o.optLong("ts", 0L);
                String snap = o.optString("snap", "");
                if (cutoff > 0 && ts < cutoff) {
                    deleteSnapshot(snap);
                    pruned = true;
                    continue;
                }
                RectF box = null;
                if (o.has("box")) {
                    JSONArray b = o.getJSONArray("box");
                    if (b.length() == 4) {
                        box = new RectF((float) b.getDouble(0), (float) b.getDouble(1),
                            (float) b.getDouble(2), (float) b.getDouble(3));
                    }
                }
                list.add(new VisionEvent(
                    o.optString("id"),
                    ts,
                    o.optString("cat"),
                    o.optString("msg"),
                    (float) o.optDouble("conf", 0.0),
                    o.optString("zone"),
                    o.optString("track"),
                    box,
                    snap
                ));
            }
            if (pruned) saveList(list);
        } catch (Exception ignored) {
        }
        return list;
    }

    public synchronized void append(VisionEvent ev, int retentionDays) {
        List<VisionEvent> current = loadAll(retentionDays);
        current.add(0, ev);
        while (current.size() > MAX_EVENTS) {
            VisionEvent removed = current.remove(current.size() - 1);
            deleteSnapshot(removed.snapshotFile);
        }
        saveList(current);
    }

    public synchronized void deleteEvent(String eventId, int retentionDays) {
        List<VisionEvent> current = loadAll(retentionDays);
        List<VisionEvent> kept = new ArrayList<>();
        for (VisionEvent ev : current) {
            if (ev.id.equals(eventId)) {
                deleteSnapshot(ev.snapshotFile);
            } else {
                kept.add(ev);
            }
        }
        saveList(kept);
    }

    public synchronized void clearAll() {
        if (eventsFile.exists()) eventsFile.delete();
        File[] files = snapDir.listFiles();
        if (files != null) {
            for (File f : files) f.delete();
        }
    }

    public synchronized String exportJson(int retentionDays) {
        List<VisionEvent> events = loadAll(retentionDays);
        SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US);
        JSONArray arr = new JSONArray();
        try {
            for (VisionEvent ev : events) {
                JSONObject o = new JSONObject();
                o.put("id", ev.id);
                o.put("timestamp", fmt.format(new Date(ev.timestampMs)));
                o.put("category", ev.category);
                o.put("description", ev.message);
                o.put("confidence", Math.round(ev.confidence * 1000) / 1000.0);
                o.put("zone", ev.zoneName);
                o.put("track", ev.trackTag);
                o.put("encrypted_snapshot_present", !ev.snapshotFile.isEmpty());
                arr.put(o);
            }
            JSONObject root = new JSONObject();
            root.put("module", "JARVIS_VISION");
            root.put("exported_at", fmt.format(new Date()));
            root.put("count", arr.length());
            root.put("events", arr);
            return root.toString(2);
        } catch (Exception e) {
            return "[]";
        }
    }

    private void saveList(List<VisionEvent> list) {
        if (secretKey == null) return;
        try {
            JSONArray arr = new JSONArray();
            for (VisionEvent ev : list) {
                JSONObject o = new JSONObject();
                o.put("id", ev.id);
                o.put("ts", ev.timestampMs);
                o.put("cat", ev.category);
                o.put("msg", ev.message);
                o.put("conf", ev.confidence);
                o.put("zone", ev.zoneName);
                o.put("track", ev.trackTag);
                o.put("snap", ev.snapshotFile);
                if (ev.box != null) {
                    o.put("box", new JSONArray()
                        .put(ev.box.left).put(ev.box.top).put(ev.box.right).put(ev.box.bottom));
                }
                arr.put(o);
            }
            byte[] enc = encrypt(arr.toString().getBytes(StandardCharsets.UTF_8));
            try (FileOutputStream fos = new FileOutputStream(eventsFile)) {
                fos.write(enc);
            }
        } catch (Exception ignored) {
        }
    }

    private void deleteSnapshot(String name) {
        if (name == null || name.isEmpty()) return;
        String safe = new File(name).getName();
        File f = new File(snapDir, safe);
        if (f.exists()) f.delete();
    }

    private static byte[] readFile(File f) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (FileInputStream fis = new FileInputStream(f)) {
            byte[] buf = new byte[4096];
            int n;
            while ((n = fis.read(buf)) != -1) bos.write(buf, 0, n);
        }
        return bos.toByteArray();
    }

    public static String unusedBase64Helper(byte[] in) {
        return Base64.encodeToString(in, Base64.NO_WRAP);
    }
}
