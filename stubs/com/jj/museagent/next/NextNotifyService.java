package com.jj.museagent.next;

import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 【占位 STUB，待替换】0.6.5 新通知监听服务（与原 AgentNotificationListener 并存）。
 * Manifest：exported=true，permission=BIND_NOTIFICATION_LISTENER_SERVICE，
 * intent-filter action=android.service.notification.NotificationListenerService，
 * label="Muse助手通知（新）"。用户需在系统通知监听设置里单独授权本服务。
 * 本 stub 只缓存最近通知摘要供界面/MCP 读取，不记正文、不自动回复；
 * 真实现需补：通知按钮点击、RemoteInput 内联回复、按应用筛选查询。
 */
public class NextNotifyService extends NotificationListenerService {
    private static volatile boolean connected;
    private static final JSONArray CACHE = new JSONArray();
    private static final int CAP = 100;

    public static boolean isConnected() { return connected; }

    public static synchronized JSONArray snapshot() {
        try { return new JSONArray(CACHE.toString()); }
        catch (Exception e) { return new JSONArray(); }
    }

    @Override public void onListenerConnected() {
        connected = true;
        Log.i("MuseNext", "NextNotifyService connected (STUB)");
    }

    @Override public void onListenerDisconnected() {
        connected = false;
        Log.i("MuseNext", "NextNotifyService disconnected (STUB)");
    }

    @Override public void onNotificationPosted(StatusBarNotification sbn) {
        try {
            JSONObject o = new JSONObject();
            o.put("key", sbn.getKey());
            o.put("package", sbn.getPackageName());
            o.put("ts", sbn.getPostTime());
            o.put("clearable", sbn.isClearable());
            synchronized (NextNotifyService.class) {
                CACHE.put(o);
                while (CACHE.length() > CAP) CACHE.remove(0);
            }
        } catch (Exception ignored) {}
    }

    @Override public void onNotificationRemoved(StatusBarNotification sbn) {
        // STUB：真实现在此同步移除缓存并记录移除事件
    }
}
