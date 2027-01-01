package com.jj.musebrowser;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.List;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/** 密码 / 油猴脚本本地存储。
 *  密码用 AndroidKeyStore AES-GCM 加密后存 SharedPreferences，密钥不出设备。
 *  油猴脚本明文存（脚本本身不是秘密），含名称/匹配/开关/代码。 */
public final class Store {
    private Store() {}

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext()
                .getSharedPreferences("browser_store", Context.MODE_PRIVATE);
    }

    // ---------------------------------------------------------- 密码

    public static final class Credential {
        public String host = "", user = "", pass = "";
    }

    private static SecretKey key() throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        if (ks.containsAlias("muse_browser_pwd")) {
            return ((KeyStore.SecretKeyEntry) ks.getEntry("muse_browser_pwd", null))
                    .getSecretKey();
        }
        KeyGenerator kg = KeyGenerator.getInstance(
                KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        kg.init(new KeyGenParameterSpec.Builder("muse_browser_pwd",
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build());
        return kg.generateKey();
    }

    private static String encrypt(String plain) throws Exception {
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.ENCRYPT_MODE, key());
        byte[] iv = c.getIV();
        byte[] enc = c.doFinal(plain.getBytes(StandardCharsets.UTF_8));
        byte[] out = new byte[iv.length + enc.length];
        System.arraycopy(iv, 0, out, 0, iv.length);
        System.arraycopy(enc, 0, out, iv.length, enc.length);
        return Base64.encodeToString(out, Base64.NO_WRAP);
    }

    private static String decrypt(String b64) throws Exception {
        byte[] raw = Base64.decode(b64, Base64.NO_WRAP);
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.DECRYPT_MODE, key(), new GCMParameterSpec(128, raw, 0, 12));
        return new String(c.doFinal(raw, 12, raw.length - 12), StandardCharsets.UTF_8);
    }

    public static List<Credential> credentials(Context ctx) {
        List<Credential> out = new ArrayList<Credential>();
        try {
            JSONArray arr = new JSONArray(prefs(ctx).getString("creds", "[]"));
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                Credential c = new Credential();
                c.host = o.optString("host");
                c.user = o.optString("user");
                try { c.pass = decrypt(o.optString("pass")); }
                catch (Throwable t) { c.pass = ""; }
                out.add(c);
            }
        } catch (Throwable ignored) {}
        return out;
    }

    public static void saveCredential(Context ctx, String host, String user, String pass)
            throws Exception {
        List<Credential> list = credentials(ctx);
        boolean found = false;
        for (Credential c : list) {
            if (c.host.equals(host) && c.user.equals(user)) {
                c.pass = pass; found = true;
            }
        }
        if (!found) {
            Credential c = new Credential();
            c.host = host; c.user = user; c.pass = pass;
            list.add(0, c);
        }
        writeCredentials(ctx, list);
    }

    public static void deleteCredential(Context ctx, int index) {
        List<Credential> list = credentials(ctx);
        if (index >= 0 && index < list.size()) list.remove(index);
        try { writeCredentials(ctx, list); } catch (Throwable ignored) {}
    }

    private static void writeCredentials(Context ctx, List<Credential> list)
            throws Exception {
        JSONArray arr = new JSONArray();
        for (Credential c : list) {
            JSONObject o = new JSONObject();
            o.put("host", c.host);
            o.put("user", c.user);
            o.put("pass", encrypt(c.pass));
            arr.put(o);
        }
        prefs(ctx).edit().putString("creds", arr.toString()).apply();
    }

    public static Credential credentialForHost(Context ctx, String host) {
        for (Credential c : credentials(ctx))
            if (c.host.equals(host)) return c;
        return null;
    }

    // ---------------------------------------------------------- 油猴脚本

    public static final class Script {
        public String name = "", match = "*", code = "";
        public boolean enabled = true;
    }

    public static List<Script> scripts(Context ctx) {
        List<Script> out = new ArrayList<Script>();
        try {
            JSONArray arr = new JSONArray(prefs(ctx).getString("scripts", "[]"));
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                Script s = new Script();
                s.name = o.optString("name");
                s.match = o.optString("match", "*");
                s.code = o.optString("code");
                s.enabled = o.optBoolean("enabled", true);
                out.add(s);
            }
        } catch (Throwable ignored) {}
        return out;
    }

    public static void writeScripts(Context ctx, List<Script> list) {
        try {
            JSONArray arr = new JSONArray();
            for (Script s : list) {
                JSONObject o = new JSONObject();
                o.put("name", s.name);
                o.put("match", s.match);
                o.put("code", s.code);
                o.put("enabled", s.enabled);
                arr.put(o);
            }
            prefs(ctx).edit().putString("scripts", arr.toString()).apply();
        } catch (Throwable ignored) {}
    }

    /** 匹配规则：* 全部；否则网址包含该字符串即命中（简单好懂）。 */
    public static boolean matches(Script s, String url) {
        if (!s.enabled || url == null) return false;
        String m = s.match == null ? "*" : s.match.trim();
        return m.isEmpty() || "*".equals(m) || url.contains(m);
    }

    // ---------------------------------------------------------- 书签/标签/语言
    public static java.util.List<String> bookmarks(Context ctx){
        java.util.List<String> out=new ArrayList<String>();
        String raw=prefs(ctx).getString("bookmarks","");
        if(raw!=null) for(String l:raw.split("\n")) if(!l.trim().isEmpty()) out.add(l);
        return out;
    }
    public static boolean toggleBookmark(Context ctx,String url,String title){
        java.util.List<String> list=bookmarks(ctx);
        for(int i=0;i<list.size();i++) if(list.get(i).split("\t",2)[0].equals(url)){
            list.remove(i); writeLines(ctx,"bookmarks",list); return false; }
        list.add(0,url+"\t"+(title==null?"":title.replace('\t',' ')));
        writeLines(ctx,"bookmarks",list); return true;
    }
    public static boolean isBookmarked(Context ctx,String url){
        for(String l:bookmarks(ctx)) if(l.split("\t",2)[0].equals(url)) return true;
        return false;
    }
    public static void removeBookmark(Context ctx,int i){
        java.util.List<String> list=bookmarks(ctx);
        if(i>=0&&i<list.size()) list.remove(i); writeLines(ctx,"bookmarks",list);
    }
    public static java.util.List<String> tabs(Context ctx){
        java.util.List<String> out=new ArrayList<String>();
        String raw=prefs(ctx).getString("tabs","");
        if(raw!=null) for(String l:raw.split("\n")) if(!l.trim().isEmpty()) out.add(l);
        return out;
    }
    public static void writeTabs(Context ctx,java.util.List<String> list){ writeLines(ctx,"tabs",list); }
    private static void writeLines(Context ctx,String key,java.util.List<String> list){
        StringBuilder sb=new StringBuilder();
        for(String l:list) sb.append(l).append('\n');
        prefs(ctx).edit().putString(key,sb.toString()).apply();
    }
    public static String getStr(Context ctx,String k,String d){ return prefs(ctx).getString(k,d); }
    public static void putStr(Context ctx,String k,String v){ prefs(ctx).edit().putString(k,v).apply(); }
    public static boolean getBool(Context ctx,String k,boolean d){ return prefs(ctx).getBoolean(k,d); }
    public static void putBool(Context ctx,String k,boolean v){ prefs(ctx).edit().putBoolean(k,v).apply(); }
}
