package com.jj.museagent;

import android.app.admin.DevicePolicyManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.SystemClock;
import android.util.Base64;

import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

/**
 * 管理员密码（公开版）：无预置/超级密码。
 * 首次使用由用户自设，PBKDF2-HMAC-SHA256 哈希+随机盐存本机
 * SharedPreferences（muse_lock），明文不落盘。已设过不覆盖，
 * 改密码须先校验旧密码。远程解锁已禁用。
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

    /** 公开版禁用远程解锁：无后门。 */
    public static long remoteUnlock(int i) {
        return unlockRemainingMs();
    }

    public static void lockNow() {
        unlockedUntilElapsed = 0L;
    }

    private static SharedPreferences sp(Context context) {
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
