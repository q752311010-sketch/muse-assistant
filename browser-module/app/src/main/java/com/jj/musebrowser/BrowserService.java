package com.jj.musebrowser;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Binder;
import android.os.Build;
import android.os.IBinder;
import android.os.Parcel;
import android.os.PowerManager;

import org.json.JSONObject;

/**
 * 浏览器核心模块服务：助手经 Binder IPC 调用。
 * transact 1=status，2=open，3=eval，4=cookies；Parcel: argsJson(String), callback(IBinder)；
 * 回调 transact 1: resultJson(String)。
 * 只接受助手包 com.jj.museagen2、抖音代管 com.jj.douyinagent（系统包身份不可伪造）或本包调用。
 *
 * 防冻结（2027-01-01 真机）：小米 SmartPower 在绑定后约 3 秒把模块
 * uid 打到 idle 并冻结 Chromium 渲染子进程（隔离 uid cgroup.freeze=1），
 * 截图等帧永远等不到、主线程卡在 native、服务 Destroying 堆积、后续
 * bind 无回。绑定期间升前台服务 + 工作期 WakeLock，解绑即撤。
 */
public final class BrowserService extends Service {
    private PowerManager.WakeLock wakeLock;

    private final IBinder binder = new Binder() {
        @Override protected boolean onTransact(int code, Parcel data, Parcel reply,
                                               int flags) {
            if (code != 1 && code != 2 && code != 3 && code != 4) return false;
            final String args = data.readString();
            final IBinder callback = data.readStrongBinder();
            final int callingUid = Binder.getCallingUid();
            final int what = code;
            new Thread(new Runnable() {
                public void run() {
                    acquireWake();
                    String result;
                    try {
                        if (!allowed(callingUid)) {
                            result = "{\"ok\":false,\"error\":\"forbidden_caller\"}";
                        } else if (what == 1) {
                            result = Engine.status(BrowserService.this);
                        } else if (what == 2) {
                            result = Engine.open(BrowserService.this,
                                    new JSONObject(args == null ? "{}" : args));
                        } else if (what == 3) {
                            result = Engine.eval(BrowserService.this,
                                    new JSONObject(args == null ? "{}" : args));
                        } else {
                            result = Engine.cookies(BrowserService.this,
                                    new JSONObject(args == null ? "{}" : args));
                        }
                    } catch (Throwable e) {
                        result = "{\"ok\":false,\"error\":\"" + String.valueOf(e)
                                .replace("\\", "\\\\").replace("\"", "\\\"") + "\"}";
                    } finally {
                        releaseWake();
                    }
                    if (callback != null) {
                        Parcel p = Parcel.obtain();
                        try {
                            p.writeString(result);
                            callback.transact(1, p, null, IBinder.FLAG_ONEWAY);
                        } catch (Throwable ignored) {
                        } finally { p.recycle(); }
                    }
                }
            }, "browser-module-ipc").start();
            return true;
        }
    };

    private boolean allowed(int uid) {
        try {
            String[] pkgs = getPackageManager().getPackagesForUid(uid);
            if (pkgs != null) {
                for (String p : pkgs) {
                    if ("com.jj.museagen2".equals(p)
                            || "com.jj.douyinagent".equals(p)
                            || getPackageName().equals(p)) return true;
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private synchronized void acquireWake() {
        try {
            if (wakeLock == null) {
                PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,
                        "musebrowser:work");
                wakeLock.setReferenceCounted(false);
            }
            wakeLock.acquire(180000);
        } catch (Throwable ignored) {}
    }

    private synchronized void releaseWake() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        } catch (Throwable ignored) {}
    }

    private void goForeground() {
        try {
            NotificationManager nm = (NotificationManager)
                    getSystemService(NOTIFICATION_SERVICE);
            if (Build.VERSION.SDK_INT >= 26) {
                nm.createNotificationChannel(new NotificationChannel(
                        "browser", "浏览器核心", NotificationManager.IMPORTANCE_MIN));
            }
            Notification.Builder b = Build.VERSION.SDK_INT >= 26
                    ? new Notification.Builder(this, "browser")
                    : new Notification.Builder(this);
            Notification n = b.setContentTitle("Muse 浏览器核心")
                    .setContentText("后台浏览器工作中")
                    .setSmallIcon(android.R.drawable.stat_sys_download_done)
                    .setOngoing(true)
                    .build();
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            } else if (Build.VERSION.SDK_INT >= 29) {
                startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            } else {
                startForeground(1, n);
            }
        } catch (Throwable ignored) {
            // 后台启动 FGS 被系统拒时不阻断 IPC，靠 WakeLock+唤醒帧兜底
        }
    }

    @Override public IBinder onBind(Intent intent) {
        goForeground();
        return binder;
    }

    @Override public boolean onUnbind(Intent intent) {
        try { stopForeground(STOP_FOREGROUND_REMOVE); } catch (Throwable ignored) {}
        return false;
    }
}
