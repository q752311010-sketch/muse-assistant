package com.jj.musebrowser;

import android.app.Activity;
import android.os.Bundle;
import android.widget.TextView;

public final class MainActivity extends Activity {
    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        TextView tv = new TextView(this);
        tv.setTextSize(18);
        tv.setPadding(48, 48, 48, 48);
        tv.setText("Muse浏览器核心模块已安装\n完整 Chromium 内核，助手需要时自动调用。\n\n"
                + Engine.status(this));
        setContentView(tv);
    }
}
