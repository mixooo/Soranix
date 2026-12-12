package com.soranix.mobile;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;

import java.nio.charset.StandardCharsets;
import java.security.KeyStore;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Soranix's own Android pieces that the page can't do itself:
 * - blowfish: Blowfish ECB over whole 8-byte blocks (Pandora's requests and its clock);
 * - keep / read / forget: a small secret (your Pandora login), locked with a key that lives in
 *   Android's keystore (it never leaves the phone's secure hardware), kept in this app's
 *   private settings.
 */
@CapacitorPlugin(name = "SoranixNative")
public class SoranixNative extends Plugin {
    @Override
    public void load() {
        // the lock screen's, the notification's, headphone and Bluetooth buttons: to the page
        PlaybackService.listener = (action, ms) -> {
            JSObject e = new JSObject();
            e.put("action", action);
            e.put("seekMs", ms);
            notifyListeners("media", e);
        };
    }

    /** The song playing now (or paused), for the lock screen and the notification. */
    @PluginMethod
    public void nowPlaying(PluginCall call) {
        if (call.getString("title", "").isEmpty()) { PlaybackService.clear(getContext()); call.resolve(); return; }
        PlaybackService.update(getContext(), call.getString("title", ""), call.getString("artist", ""), call.getString("album", ""),
                call.getString("art", ""), Boolean.TRUE.equals(call.getBoolean("playing", false)),
                (long) (double) call.getDouble("pos", 0.0), (long) (double) call.getDouble("dur", 0.0));
        call.resolve();
    }

    private static final String KEY_ALIAS = "soranix-secrets";
    private static final String PREFS = "soranix-secrets";

    private static byte[] fromHex(String h) {
        byte[] b = new byte[h.length() / 2];
        for (int i = 0; i < b.length; i++) b[i] = (byte) Integer.parseInt(h.substring(i * 2, i * 2 + 2), 16);
        return b;
    }

    private static String toHex(byte[] b) {
        StringBuilder s = new StringBuilder(b.length * 2);
        for (byte x : b) s.append(String.format("%02x", x & 0xff));
        return s.toString();
    }

    @PluginMethod
    public void blowfish(PluginCall call) {
        try {
            byte[] data = fromHex(call.getString("hex", ""));
            byte[] key = call.getString("key", "").getBytes(StandardCharsets.UTF_8);
            if (data.length % 8 != 0) { call.reject("Blowfish needs whole 8-byte blocks"); return; }
            Cipher c = Cipher.getInstance("Blowfish/ECB/NoPadding");
            c.init(Boolean.TRUE.equals(call.getBoolean("encrypt", true)) ? Cipher.ENCRYPT_MODE : Cipher.DECRYPT_MODE, new SecretKeySpec(key, "Blowfish"));
            JSObject r = new JSObject();
            r.put("hex", toHex(c.doFinal(data)));
            call.resolve(r);
        } catch (Exception e) {
            call.reject("Blowfish failed: " + e.getMessage());
        }
    }

    private SecretKey secretKey() throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        if (ks.containsAlias(KEY_ALIAS)) return ((KeyStore.SecretKeyEntry) ks.getEntry(KEY_ALIAS, null)).getSecretKey();
        KeyGenerator g = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        g.init(new KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256).build());
        return g.generateKey();
    }

    private SharedPreferences prefs() {
        return getContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    @PluginMethod
    public void keep(PluginCall call) {
        try {
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, secretKey());
            byte[] sealed = c.doFinal(call.getString("value", "").getBytes(StandardCharsets.UTF_8));
            String v = Base64.encodeToString(c.getIV(), Base64.NO_WRAP) + ":" + Base64.encodeToString(sealed, Base64.NO_WRAP);
            prefs().edit().putString(call.getString("name", ""), v).apply();
            call.resolve();
        } catch (Exception e) {
            call.reject("Could not lock it: " + e.getMessage());
        }
    }

    @PluginMethod
    public void read(PluginCall call) {
        JSObject r = new JSObject();
        try {
            String v = prefs().getString(call.getString("name", ""), null);
            if (v != null) {
                String[] p = v.split(":", 2);
                Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
                c.init(Cipher.DECRYPT_MODE, secretKey(), new GCMParameterSpec(128, Base64.decode(p[0], Base64.NO_WRAP)));
                r.put("value", new String(c.doFinal(Base64.decode(p[1], Base64.NO_WRAP)), StandardCharsets.UTF_8));
            }
        } catch (Exception e) {
            // (the key changed or the data is damaged: as if nothing was kept)
        }
        call.resolve(r);
    }

    /** The audio relay's address on this phone (it starts on first use). */
    @PluginMethod
    public void relay(PluginCall call) {
        try {
            JSObject r = new JSObject();
            r.put("base", "http://127.0.0.1:" + AudioRelay.start() + "/a?u=");
            call.resolve(r);
        } catch (Exception e) {
            call.reject("Audio relay failed: " + e.getMessage());
        }
    }

    /** A server the player has links to (your Navidrome or Plex server): the relay may fetch from it. */
    @PluginMethod
    public void relayAllow(PluginCall call) {
        String h = call.getString("host", "").toLowerCase(java.util.Locale.ROOT);
        if (!h.isEmpty()) AudioRelay.extraHosts.add(h);
        call.resolve();
    }

    /** A page in the phone's browser (Plex's sign-in, help pages). */
    @PluginMethod
    public void openUrl(PluginCall call) {
        String u = call.getString("url", "");
        if (!u.startsWith("https://") && !u.startsWith("http://")) { call.reject("not a web address"); return; }
        android.content.Intent i = new android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(u));
        i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
        getContext().startActivity(i);
        call.resolve();
    }

    @PluginMethod
    public void forget(PluginCall call) {
        prefs().edit().remove(call.getString("name", "")).apply();
        call.resolve();
    }
}
