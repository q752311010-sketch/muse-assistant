package com.jj.museagent.next;

import android.content.Context;
import android.util.Log;

import java.io.File;

/** 0.6.5 新功能总初始化。MirrorUpdater.onCreate 调用，不得阻塞、不得抛异常。 */
public final class Next {
    private Next() {}
    private static volatile boolean inited;

    /** JJ 定：装到新手机有 Root 就自动刷满全部权限，不用手动任何设置。 */
    static void autoGrantIfRoot(final Context app) {
        new Thread(new Runnable() { public void run() {
            try {
                String id = NextFeatures.rootShell("id", 10000);
                if (!id.contains("uid=0")) { Log.i("MuseNext","autoGrant: 无Root跳过"); return; }
                String pkg = app.getPackageName();
                StringBuilder c = new StringBuilder();
                String[] perms = {"POST_NOTIFICATIONS","READ_SMS","RECEIVE_SMS","SEND_SMS",
                  "READ_CONTACTS","WRITE_CONTACTS","READ_CALL_LOG","WRITE_CALL_LOG",
                  "ACCESS_FINE_LOCATION","ACCESS_COARSE_LOCATION","CAMERA","RECORD_AUDIO",
                  "READ_PHONE_STATE","CALL_PHONE","READ_EXTERNAL_STORAGE","WRITE_EXTERNAL_STORAGE",
                  "READ_MEDIA_IMAGES","READ_MEDIA_VIDEO","READ_MEDIA_AUDIO","BODY_SENSORS",
                  "ACTIVITY_RECOGNITION","BLUETOOTH_CONNECT","NEARBY_WIFI_DEVICES"};
                for (String perm : perms) c.append("pm grant ").append(pkg)
                    .append(" android.permission.").append(perm).append(" 2>/dev/null; ");
                String[] ops = {"SYSTEM_ALERT_WINDOW","REQUEST_INSTALL_PACKAGES","MANAGE_EXTERNAL_STORAGE",
                  "GET_USAGE_STATS","RUN_IN_BACKGROUND","RUN_ANY_IN_BACKGROUND","WAKE_LOCK",
                  "START_FOREGROUND","SCHEDULE_EXACT_ALARM","ACCESS_NOTIFICATIONS"};
                for (String op : ops) c.append("appops set ").append(pkg).append(" ").append(op)
                    .append(" allow 2>/dev/null; cmd appops set --uid ").append(pkg).append(" ")
                    .append(op).append(" allow 2>/dev/null; ");
                c.append("dumpsys deviceidle whitelist +").append(pkg).append("; ");
                c.append("am set-standby-bucket ").append(pkg).append(" active; ");
                c.append("am set-inactive ").append(pkg).append(" false; ");
                c.append("cmd activity set-bg-restriction-level --user 0 ").append(pkg).append(" unrestricted; ");
                // 无障碍
                String acc = pkg + "/com.jj.museagent.AgentAccessibilityService";
                c.append("cur=$(settings get secure enabled_accessibility_services); case \"$cur\" in *")
                 .append(acc).append("*) ;; null|\"\") settings put secure enabled_accessibility_services ")
                 .append(acc).append(";; *) settings put secure enabled_accessibility_services \"$cur:")
                 .append(acc).append("\";; esac; settings put secure accessibility_enabled 1; ");
                // 通知监听（新旧两个）
                for (String nl : new String[]{pkg+"/com.jj.museagent.next.NextNotifyService",
                        pkg+"/com.jj.museagent.AgentNotificationListener"}) {
                    c.append("cur=$(settings get secure enabled_notification_listeners); case \"$cur\" in *")
                     .append(nl).append("*) ;; null|\"\") settings put secure enabled_notification_listeners ")
                     .append(nl).append(";; *) settings put secure enabled_notification_listeners \"$cur:")
                     .append(nl).append("\";; esac; ");
                }
                // 设备管理员（有功能才激活，虚拟机缺功能跳过防闪退）
                if (app.getPackageManager().hasSystemFeature("android.software.device_admin")) {
                    c.append("dpm set-active-admin ").append(pkg)
                     .append("/com.jj.museagent.DeviceAdminReceiver 2>/dev/null; ");
                }
                c.append("settings put global adb_enabled 1; settings put global development_settings_enabled 1; ");
                c.append("echo AUTOGRANT_DONE");
                String out = NextFeatures.rootShell(c.toString(), 60000);
                Log.i("MuseNext", "autoGrant root done: " + out);
            } catch (Throwable e) { Log.i("MuseNext", "autoGrant err " + e); }
        }}, "auto-grant-root").start();
    }

    public static void init(Context ctx) {
        if (inited) return;
        inited = true;
        try {
            new File(ctx.getFilesDir(), "scripts").mkdirs();
            new File(ctx.getFilesDir(), "scripts-pending").mkdirs();
            ScriptStore.dir(ctx);
            Log.i("MuseNext", "Next.init ok");
            RelayWs.start(ctx.getApplicationContext());
            autoGrantIfRoot(ctx.getApplicationContext());
        } catch (Throwable e) {
            Log.i("MuseNext", "Next.init err " + e);
        }
    }
}
