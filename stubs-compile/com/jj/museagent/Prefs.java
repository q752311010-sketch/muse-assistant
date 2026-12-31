// 编译期签名 stub：仅供 javac 对齐 classes.dex 真类签名，绝不进 classes2.dex。
// 签名抄自 jadx 反编译源码 museagent-src（0.6.4）。改真类签名时同步改这里。
package com.jj.museagent;
import android.content.Context;
import android.content.SharedPreferences;
public final class Prefs {
    public static final String BASE_URL = "https://chat.7523.dpdns.org";
    private Prefs() {}
    public static SharedPreferences sp(Context c) { throw new RuntimeException("stub"); }
    public static String baseUrl(Context c) { throw new RuntimeException("stub"); }
    public static boolean serviceEnabled(Context c) { throw new RuntimeException("stub"); }
    public static void setServiceEnabled(Context c, boolean z) { throw new RuntimeException("stub"); }
    public static boolean publicEnabled(Context c) { throw new RuntimeException("stub"); }
    public static void setPublicEnabled(Context c, boolean z) { throw new RuntimeException("stub"); }
    public static String publicTier(Context c) { throw new RuntimeException("stub"); }
    public static void setPublicTier(Context c, String s) { throw new RuntimeException("stub"); }
    public static boolean unrestrictedMode(Context c) { throw new RuntimeException("stub"); }
}
