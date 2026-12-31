package com.jj.museagent.next;

/*
 * Muse 助手 0.6.5 功能层：通知读取 / 按钮点击 / RemoteInput 内联回复。
 *
 * 【整合者注意：Manifest 需新增声明（本文件不改 Manifest）】
 *   <service android:name="com.jj.museagent.next.NextNotifyService"
 *       android:label="Muse助手通知操作"
 *       android:exported="true"
 *       android:permission="android.permission.BIND_NOTIFICATION_LISTENER_SERVICE">
 *       <intent-filter>
 *           <action android:name="android.service.notification.NotificationListenerService" />
 *       </intent-filter>
 *   </service>
 *
 * 说明：
 * - 与现有 AgentNotificationListener 并存，系统允许多个通知监听器同时工作，
 *   现有监听器的事件记录逻辑不受影响。
 * - 但用户必须在系统设置「通知使用权 / 通知访问权限」里单独给本监听器授权，
 *   否则 onListenerConnected 不会被调用、缓存恒空。NextFeatures 的
 *   notification_* 工具会检测未授权并返回明确提示（含跳转设置的说明）。
 * - 本类只做静态缓存：key -> StatusBarNotification（含 actions 的 PendingIntent
 *   与 RemoteInput），供 NextFeatures.notification_list/action/reply 使用。
 *   不落盘、不自动回复；回复/点击只在工具被显式调用时发生。
 */
import android.content.ComponentName;
import android.content.Context;
import android.provider.Settings;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

public class NextNotifyService extends NotificationListenerService {

    private static final ConcurrentHashMap<String, StatusBarNotification> CACHE =
            new ConcurrentHashMap<String, StatusBarNotification>();
    private static volatile boolean connected = false;
    private static volatile long connectedAt = 0L;

    public static boolean isConnected() {
        return connected;
    }

    public static long connectedAt() {
        return connectedAt;
    }

    /** 当前缓存的全部通知（快照，顺序不定，调用方自行排序）。 */
    public static List<StatusBarNotification> snapshot() {
        return new ArrayList<StatusBarNotification>(CACHE.values());
    }

    public static StatusBarNotification get(String key) {
        if (key == null) return null;
        return CACHE.get(key);
    }

    public static int cacheSize() {
        return CACHE.size();
    }

    /**
     * 用户是否已在系统设置里给本监听器授权。
     * 读 Settings.Secure.enabled_notification_listeners（冒号分隔的组件名列表），
     * 不依赖连接状态；未授权时工具层据此返回明确提示。
     */
    public static boolean isAuthorized(Context ctx) {
        try {
            String flat = Settings.Secure.getString(ctx.getContentResolver(),
                    "enabled_notification_listeners");
            if (flat == null || flat.length() == 0) return false;
            ComponentName me = new ComponentName(ctx, NextNotifyService.class);
            String myFlat = me.flattenToString();
            String myShort = me.flattenToShortString();
            String[] parts = flat.split(":");
            for (int i = 0; i < parts.length; i++) {
                String p = parts[i].trim();
                if (p.equals(myFlat) || p.equals(myShort)) return true;
                ComponentName cn = ComponentName.unflattenFromString(p);
                if (cn != null && cn.getPackageName().equals(ctx.getPackageName())
                        && cn.getClassName().equals(NextNotifyService.class.getName())) {
                    return true;
                }
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    @Override
    public void onListenerConnected() {
        connected = true;
        connectedAt = System.currentTimeMillis();
        try {
            StatusBarNotification[] active = getActiveNotifications();
            if (active != null) {
                for (int i = 0; i < active.length; i++) {
                    if (active[i] != null && active[i].getKey() != null) {
                        CACHE.put(active[i].getKey(), active[i]);
                    }
                }
            }
        } catch (Exception ignored) {
        }
    }

    @Override
    public void onListenerDisconnected() {
        connected = false;
        // 不清缓存：断开多为系统重启监听器，保留最后快照供查询，
        // 工具层会带 connected=false 标记，调用方知道可能过期。
    }

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        if (sbn != null && sbn.getKey() != null) {
            CACHE.put(sbn.getKey(), sbn);
        }
    }

    @Override
    public void onNotificationRemoved(StatusBarNotification sbn) {
        if (sbn != null && sbn.getKey() != null) {
            CACHE.remove(sbn.getKey());
        }
    }
}
