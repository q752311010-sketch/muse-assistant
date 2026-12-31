// 编译期签名 stub：仅供 javac 对齐 classes.dex 真类签名，绝不进 classes2.dex。
// 签名抄自 jadx 反编译源码 museagent-src（0.6.4）。改真类签名时同步改这里。
package com.jj.museagent;
public final class TailnetBridge {
    public static final int PORT = 18766;
    public static final Status STATUS = new Status();
    public static final class Status {
        public volatile String authUrl, dnsName, error, funnel, funnelReason, health, ip;
        public volatile long lastDirectVisitAt, lastStatusAt, stateSince, unhealthySince;
        public volatile int online, peers;
        public volatile boolean running, controlOk, relayOk;
        public volatile String tailnet, user;
        public volatile String state = "Stopped";
        public boolean loggedIn() { throw new RuntimeException("stub"); }
        public boolean directOk() { throw new RuntimeException("stub"); }
        public boolean needsLogin() { throw new RuntimeException("stub"); }
        public String text() { throw new RuntimeException("stub"); }
    }
}
