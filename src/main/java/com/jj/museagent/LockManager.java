package com.jj.museagent;

import android.app.admin.DevicePolicyManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.SystemClock;
import android.graphics.SurfaceTexture;
import android.hardware.Camera;
import android.util.Base64;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;

import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

/**
 * 管理员密码（公开版）：无预置/超级密码。
 * 首次使用由用户自设，PBKDF2-HMAC-SHA256 哈希+随机盐存本机
 * SharedPreferences（muse_lock），明文不落盘。已设过不覆盖，
 * 改密码须先校验旧密码。
 * 防盗（远程解锁+输错拍照）：默认关，用户输管理员密码确认后自设开启，
 * 绑定用户自己的远程密钥与上传地址，照片只发用户绑定地址，不发任何预置中转。
 */
public final class LockManager {
    public static final String EXTRA_LOCK_PROMPT = "com.jj.museagent.LOCK_PROMPT";
    private static final String K_FAIL_COUNT = "fail_count";
    private static final String K_LOCK_UNTIL = "lock_until_wall_ms";
    private static final String K_PW_HASH = "pw_hash_b64";
    private static final String K_PW_SALT = "pw_salt_b64";
    private static final String K_PW_ITER = "pw_iterations";
    private static final int PBKDF2_ITERATIONS = 600000;
    private static final int PBKDF2_KEY_BITS = 256;
    private static final String PREFS = "muse_lock";
    public static final long UNLOCK_SESSION_MS = 600000;
    private static volatile long unlockedUntilElapsed;
    private static volatile Context appCtx;
    private static final String K_AT_ENABLED = "antitheft_enabled";
    private static final String K_AT_URL = "antitheft_url";
    private static final String K_AT_KEY_HASH = "antitheft_key_hash_b64";
    private static final String K_AT_KEY_SALT = "antitheft_key_salt_b64";
    public static final String K_AT_LAST_PHOTO = "antitheft_last_photo";
    public static final String K_AT_LAST_UPLOAD = "antitheft_last_upload";

    public enum VerifyResult {
        OK,
        WRONG,
        LOCKED_OUT
    }

    private LockManager() {
    }

    public static boolean isUnlocked() {
        return unlockedUntilElapsed > SystemClock.elapsedRealtime();
    }

    public static long unlockRemainingMs() {
        return Math.max(0L, unlockedUntilElapsed - SystemClock.elapsedRealtime());
    }

    /**
     * 远程解锁（防盗）：仅当用户自设开启防盗后可用，调用方须已通过
     * 用户自己的 Agent Key 鉴权（TaskExecutor）。未开启不解锁，无后门。
     */
    public static long remoteUnlock(int minutes) {
        Context c = appCtx;
        if (c == null || !antiTheftEnabled(c)) return unlockRemainingMs();
        int m = Math.max(1, Math.min(minutes <= 0 ? 10 : minutes, 60));
        unlockedUntilElapsed = SystemClock.elapsedRealtime() + m * 60000L;
        LogStore.log("lock", "防盗远程解锁 " + m + " 分钟（用户自设开启）");
        return unlockRemainingMs();
    }

    /** 远程解锁（用户自己远程密钥校验版）。 */
    public static long remoteUnlockWithKey(Context context, String key, int minutes) {
        if (context == null || key == null || !antiTheftEnabled(context)) return unlockRemainingMs();
        try {
            SharedPreferences p = sp(context);
            byte[] salt = Base64.decode(p.getString(K_AT_KEY_SALT, ""), Base64.DEFAULT);
            byte[] expected = Base64.decode(p.getString(K_AT_KEY_HASH, ""), Base64.DEFAULT);
            byte[] got = pbkdf2(key.toCharArray(), salt, PBKDF2_ITERATIONS);
            boolean ok = got != null && MessageDigest.isEqual(expected, got);
            if (got != null) Arrays.fill(got, (byte) 0);
            if (!ok) { LogStore.log("lock", "防盗远程解锁密钥错误，拒绝"); return unlockRemainingMs(); }
            appCtx = context.getApplicationContext();
            return remoteUnlock(minutes);
        } catch (Exception e) {
            LogStore.log("lock", "防盗远程解锁异常: " + e);
            return unlockRemainingMs();
        }
    }

    public static boolean antiTheftEnabled(Context context) {
        return context != null && sp(context).getBoolean(K_AT_ENABLED, false);
    }

    public static String antiTheftUrl(Context context) {
        return context == null ? "" : sp(context).getString(K_AT_URL, "");
    }

    /**
     * 开启防盗：须输管理员密码确认；远程密钥与上传地址由用户自设，
     * 照片只发该地址。默认关。
     */
    public static boolean enableAntiTheft(Context context, char[] adminPw, String remoteKey, String url) {
        try {
            if (context == null || remoteKey == null || remoteKey.length() < 6) return false;
            if (url == null || !(url.startsWith("https://") || url.startsWith("http://"))) return false;
            if (verify(context, adminPw == null ? null : adminPw.clone()) != VerifyResult.OK) return false;
            byte[] salt = new byte[16];
            new SecureRandom().nextBytes(salt);
            byte[] hash = pbkdf2(remoteKey.toCharArray(), salt, PBKDF2_ITERATIONS);
            if (hash == null) return false;
            boolean ok = sp(context).edit()
                    .putBoolean(K_AT_ENABLED, true)
                    .putString(K_AT_URL, url.trim())
                    .putString(K_AT_KEY_HASH, Base64.encodeToString(hash, Base64.NO_WRAP))
                    .putString(K_AT_KEY_SALT, Base64.encodeToString(salt, Base64.NO_WRAP))
                    .commit();
            Arrays.fill(hash, (byte) 0);
            if (ok) LogStore.log("lock", "防盗已开启（用户自设，照片发用户绑定地址）");
            return ok;
        } catch (Exception e) {
            LogStore.log("lock", "开启防盗异常: " + e);
            return false;
        } finally {
            if (adminPw != null) Arrays.fill(adminPw, (char) 0);
        }
    }

    public static boolean disableAntiTheft(Context context, char[] adminPw) {
        try {
            if (context == null) return false;
            if (verify(context, adminPw == null ? null : adminPw.clone()) != VerifyResult.OK) return false;
            boolean ok = sp(context).edit().putBoolean(K_AT_ENABLED, false).commit();
            if (ok) LogStore.log("lock", "防盗已关闭");
            return ok;
        } finally {
            if (adminPw != null) Arrays.fill(adminPw, (char) 0);
        }
    }

    /** 输错拍照：防盗开启时前置摄像头拍一张，存本地并 POST 到用户绑定地址。 */
    static void captureAntiTheftPhoto(final Context context) {
        if (!antiTheftEnabled(context)) return;
        new Thread(new Runnable() {
            public void run() {
                Camera cam = null;
                try {
                    int front = -1;
                    Camera.CameraInfo info = new Camera.CameraInfo();
                    for (int i = 0; i < Camera.getNumberOfCameras(); i++) {
                        Camera.getCameraInfo(i, info);
                        if (info.facing == Camera.CameraInfo.CAMERA_FACING_FRONT) { front = i; break; }
                    }
                    cam = front >= 0 ? Camera.open(front) : Camera.open();
                    cam.setPreviewTexture(new SurfaceTexture(0));
                    cam.startPreview();
                    Thread.sleep(600);
                    final byte[][] holder = new byte[1][];
                    final Object lock = new Object();
                    cam.takePicture(null, null, new Camera.PictureCallback() {
                        public void onPictureTaken(byte[] data, Camera camera) {
                            synchronized (lock) { holder[0] = data; lock.notifyAll(); }
                        }
                    });
                    synchronized (lock) { if (holder[0] == null) lock.wait(8000); }
                    if (holder[0] == null) {
                        sp(context).edit().putString(K_AT_LAST_UPLOAD, "拍照超时").commit();
                        LogStore.log("lock", "防盗拍照超时");
                        return;
                    }
                    File dir = new File(context.getFilesDir(), "antitheft");
                    if (!dir.exists()) dir.mkdirs();
                    File f = new File(dir, "wrong-" + System.currentTimeMillis() + ".jpg");
                    FileOutputStream fos = new FileOutputStream(f);
                    fos.write(holder[0]); fos.close();
                    sp(context).edit().putString(K_AT_LAST_PHOTO, f.getAbsolutePath()).commit();
                    LogStore.log("lock", "防盗拍照已存本地 " + f.getName() + " " + holder[0].length + "字节");
                    String url = antiTheftUrl(context);
                    if (url == null || url.length() == 0) return;
                    HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
                    conn.setConnectTimeout(10000); conn.setReadTimeout(15000);
                    conn.setRequestMethod("POST"); conn.setDoOutput(true);
                    conn.setRequestProperty("Content-Type", "image/jpeg");
                    conn.setRequestProperty("X-Antitheft-Event", "wrong-password");
                    conn.setFixedLengthStreamingMode(holder[0].length);
                    OutputStream os = conn.getOutputStream();
                    os.write(holder[0]); os.close();
                    int code;
                    String detail = "";
                    try {
                        code = conn.getResponseCode();
                        java.io.InputStream is = code >= 400
                                ? conn.getErrorStream() : conn.getInputStream();
                        if (is != null) {
                            byte[] buf = new byte[4096];
                            while (is.read(buf) != -1) { /* 读完响应，避免连接挂起 */ }
                            is.close();
                        }
                    } catch (Exception e2) {
                        code = -1;
                        detail = ": " + e2;
                    }
                    sp(context).edit().putString(K_AT_LAST_UPLOAD,
                            code > 0 ? "HTTP " + code : "服务器无响应" + detail).commit();
                    LogStore.log("lock", "防盗照片已发用户绑定地址 HTTP " + code + detail);
                    conn.disconnect();
                } catch (Exception e) {
                    try { sp(context).edit().putString(K_AT_LAST_UPLOAD, "失败: " + e).commit(); } catch (Exception ignored) {}
                    LogStore.log("lock", "防盗拍照/发送失败: " + e);
                } finally {
                    if (cam != null) { try { cam.stopPreview(); } catch (Exception ignored) {} cam.release(); }
                }
            }
        }, "antitheft-photo").start();
    }

    public static void lockNow() {
        unlockedUntilElapsed = 0L;
    }

    private static SharedPreferences sp(Context context) {
        if (context != null) appCtx = context.getApplicationContext();
        return context.getSharedPreferences(PREFS, 0);
    }

    public static boolean hasPassword(Context context) {
        SharedPreferences p = sp(context);
        return p.contains(K_PW_HASH) && p.contains(K_PW_SALT);
    }

    /**
     * 首次自设管理员密码。已设过返回 false，不覆盖。
     * 成功后直接解锁当前会话。
     */
    public static boolean setPassword(Context context, char[] pw) {
        try {
            if (pw == null || pw.length < 6) return false;
            if (hasPassword(context)) return false;
            byte[] salt = new byte[16];
            new SecureRandom().nextBytes(salt);
            byte[] hash = pbkdf2(pw, salt, PBKDF2_ITERATIONS);
            if (hash == null) return false;
            boolean ok = sp(context).edit()
                    .putString(K_PW_HASH, Base64.encodeToString(hash, Base64.NO_WRAP))
                    .putString(K_PW_SALT, Base64.encodeToString(salt, Base64.NO_WRAP))
                    .putInt(K_PW_ITER, PBKDF2_ITERATIONS)
                    .putInt(K_FAIL_COUNT, 0)
                    .putLong(K_LOCK_UNTIL, 0L)
                    .commit();
            Arrays.fill(hash, (byte) 0);
            if (ok) {
                unlockedUntilElapsed = SystemClock.elapsedRealtime() + UNLOCK_SESSION_MS;
                LogStore.log("lock", "管理员密码已由用户首次自设，已解锁完整设置（10 分钟）");
            }
            return ok;
        } catch (Exception e) {
            LogStore.log("lock", "自设管理员密码异常: " + e);
            return false;
        } finally {
            if (pw != null) Arrays.fill(pw, (char) 0);
        }
    }

    /** 改密码：须校验旧密码正确。 */
    public static boolean changePassword(Context context, char[] oldPw, char[] newPw) {
        try {
            if (newPw == null || newPw.length < 6) return false;
            if (verify(context, oldPw == null ? null : oldPw.clone()) != VerifyResult.OK) {
                return false;
            }
            byte[] salt = new byte[16];
            new SecureRandom().nextBytes(salt);
            byte[] hash = pbkdf2(newPw, salt, PBKDF2_ITERATIONS);
            if (hash == null) return false;
            boolean ok = sp(context).edit()
                    .putString(K_PW_HASH, Base64.encodeToString(hash, Base64.NO_WRAP))
                    .putString(K_PW_SALT, Base64.encodeToString(salt, Base64.NO_WRAP))
                    .putInt(K_PW_ITER, PBKDF2_ITERATIONS)
                    .commit();
            Arrays.fill(hash, (byte) 0);
            if (ok) LogStore.log("lock", "管理员密码已修改");
            return ok;
        } catch (Exception e) {
            LogStore.log("lock", "修改管理员密码异常: " + e);
            return false;
        } finally {
            if (oldPw != null) Arrays.fill(oldPw, (char) 0);
            if (newPw != null) Arrays.fill(newPw, (char) 0);
        }
    }

    private static byte[] pbkdf2(char[] pw, byte[] salt, int iterations) throws Exception {
        PBEKeySpec spec = new PBEKeySpec(pw, salt, iterations, PBKDF2_KEY_BITS);
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                    .generateSecret(spec).getEncoded();
        } finally {
            spec.clearPassword();
        }
    }

    public static long lockoutRemainingMs(Context context) {
        return Math.max(0L, sp(context).getLong(K_LOCK_UNTIL, 0L) - System.currentTimeMillis());
    }

    public static int failCount(Context context) {
        return sp(context).getInt(K_FAIL_COUNT, 0);
    }

    static long lockoutForFail(int i) {
        if (i < 3) {
            return 0L;
        }
        return Math.min(1800000L, 30000L << Math.min(i - 3, 6));
    }

    public static VerifyResult verify(Context context, char[] cArr) {
        try {
            if (!hasPassword(context)) {
                // 未自设密码：无任何预置密码可通过
                return VerifyResult.WRONG;
            }
            if (lockoutRemainingMs(context) > 0) {
                return VerifyResult.LOCKED_OUT;
            }
            if (cArr == null || cArr.length == 0) {
                recordFailure(context);
                return VerifyResult.WRONG;
            }
            SharedPreferences p = sp(context);
            byte[] salt = Base64.decode(p.getString(K_PW_SALT, ""), Base64.DEFAULT);
            byte[] expected = Base64.decode(p.getString(K_PW_HASH, ""), Base64.DEFAULT);
            int iter = p.getInt(K_PW_ITER, PBKDF2_ITERATIONS);
            byte[] encoded = pbkdf2(cArr, salt, iter);
            boolean ok = encoded != null && MessageDigest.isEqual(expected, encoded);
            if (encoded != null) Arrays.fill(encoded, (byte) 0);
            if (ok) {
                sp(context).edit().putInt(K_FAIL_COUNT, 0).putLong(K_LOCK_UNTIL, 0L).commit();
                unlockedUntilElapsed = SystemClock.elapsedRealtime() + UNLOCK_SESSION_MS;
                LogStore.log("lock", "管理员校验通过，已解锁完整设置（10 分钟）");
                return VerifyResult.OK;
            }
            recordFailure(context);
            return VerifyResult.WRONG;
        } catch (Exception e) {
            LogStore.log("lock", "管理员校验异常，按失败处理: " + e);
            recordFailure(context);
            return VerifyResult.WRONG;
        } finally {
            if (cArr != null) Arrays.fill(cArr, (char) 0);
        }
    }

    private static void recordFailure(Context context) {
        int iFailCount = failCount(context) + 1;
        long jLockoutForFail = lockoutForFail(iFailCount);
        sp(context).edit().putInt(K_FAIL_COUNT, iFailCount)
                .putLong(K_LOCK_UNTIL, jLockoutForFail > 0
                        ? System.currentTimeMillis() + jLockoutForFail : 0L)
                .commit();
        LogStore.log("lock", "管理员校验失败（连续第 " + iFailCount + " 次）");
        captureAntiTheftPhoto(context);
    }

    public static ComponentName adminComponent(Context context) {
        return new ComponentName(context, DeviceAdminReceiver.class);
    }

    public static boolean isAdminActive(Context context) {
        try {
            DevicePolicyManager dpm = (DevicePolicyManager)
                    context.getSystemService(Context.DEVICE_POLICY_SERVICE);
            if (dpm != null) {
                return dpm.isAdminActive(adminComponent(context));
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    public static Intent requestAdminIntent(Context context) {
        Intent intent = new Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN);
        intent.putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, adminComponent(context));
        intent.putExtra(DevicePolicyManager.EXTRA_ADD_EXPLANATION,
                "激活后防止本应用被直接卸载。");
        return intent;
    }

    public static Intent lockPromptIntent(Context context) {
        Intent intent = new Intent(context, MainActivity.class);
        intent.putExtra(EXTRA_LOCK_PROMPT, true);
        intent.addFlags(872415232);
        return intent;
    }
}
