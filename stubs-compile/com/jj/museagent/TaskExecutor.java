// 编译期签名 stub：仅供 javac 对齐 classes.dex 真类签名，绝不进 classes2.dex。
// 签名抄自 jadx 反编译源码 museagent-src（0.6.4）。改真类签名时同步改这里。
package com.jj.museagent;
import android.content.Context;
public final class TaskExecutor {
    public static final class Outcome {
        public final boolean degraded;
        public final boolean ok;
        public final String result;
        Outcome(boolean ok, String result) { this.ok = ok; this.result = result; this.degraded = false; }
    }
    public static Outcome execute(Context c, String jobId, String prompt) { throw new RuntimeException("stub"); }
}
