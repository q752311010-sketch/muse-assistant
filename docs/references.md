# 参考项目（只参考，不整包引入未审查代码）

JJ 2026-12-30 同意借参考：以下只借思路/做法，引入任何代码前单独审查。

- **Cefrium SDK**：完整 Chromium 内核方案（Chromium 158，约 168MiB，
  需 JDK25 类 + resources 合并）。0.6.5 可行性实测中，未定案不进包；
  NextBrowser 先反射调用、未就绪降级。
- **android-agent-mcp / phone-agent**：控件树做法（无障碍节点树读屏、
  按文字找按钮点中心坐标）。NextFeatures.screen_tree/click_text 参考此路线：
  先读控件树操作、读不懂再截图，省 token。
- **libtsgo 脚本检查**：脚本预检思路（语法检查 + 危险命令警告不拦截、
  保存批准策略分档）。NextFeatures.script_* 参考：sh -n 预检 +
  危险模式警告 + approve/free/deny 三档。
- **DroidPod**：界面布局（首页状态、常用大开关、活动记录与设置分开）、
  按文字找按钮点中心、脚本预检与保存批准策略。对比报告：
  `~/workspace/apps/droidpod-architecture.md`、
  吸取方案 `~/workspace/apps/droidpod-absorb-plan-0.6.5.md`。
