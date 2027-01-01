package com.jj.musebrowser;

import android.app.Service;
import android.content.Intent;
import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;

import org.json.JSONObject;

/**
 * 浏览器核心模块服务：助手经 Binder IPC 调用。
 * transact 1=status，2=open；Parcel: argsJson(String), callback(IBinder)；
 * 回调 transact 1: resultJson(String)。
 * 只接受助手包 com.jj.museagen2（系统包身份不可伪造）或本包调用。
 */
public final class BrowserService extends Service {
    private final IBinder binder = new Binder() {
        @Override protected boolean onTransact(int code, Parcel data, Parcel reply,
                                               int flags) {
            if (code != 1 && code != 2) return false;
            final String args = data.readString();
            final IBinder callback = data.readStrongBinder();
            final int callingUid = Binder.getCallingUid();
            final int what = code;
            new Thread(new Runnable() {
                public void run() {
                    String result;
                    try {
                        if (!allowed(callingUid)) {
                            result = "{\"ok\":false,\"error\":\"forbidden_caller\"}";
                        } else if (what == 1) {
                            result = Engine.status(BrowserService.this);
                        } else {
                            result = Engine.open(BrowserService.this,
                                    new JSONObject(args == null ? "{}" : args));
                        }
                    } catch (Throwable e) {
                        result = "{\"ok\":false,\"error\":\"" + String.valueOf(e)
                                .replace("\\", "\\\\").replace("\"", "\\\"") + "\"}";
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
                            || getPackageName().equals(p)) return true;
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    @Override public IBinder onBind(Intent intent) { return binder; }
}
