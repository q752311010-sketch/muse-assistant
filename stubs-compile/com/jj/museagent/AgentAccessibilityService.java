// 编译期签名 stub：仅供 javac 对齐 classes.dex 真类签名，绝不进 classes2.dex。
package com.jj.museagent;
import android.accessibilityservice.AccessibilityService;
import android.view.accessibility.AccessibilityEvent;
public class AgentAccessibilityService extends AccessibilityService {
    public static AgentAccessibilityService instance() { throw new RuntimeException("stub"); }
    public static boolean isRunning() { throw new RuntimeException("stub"); }
    @Override public void onAccessibilityEvent(AccessibilityEvent event) {}
    @Override public void onInterrupt() {}
}
