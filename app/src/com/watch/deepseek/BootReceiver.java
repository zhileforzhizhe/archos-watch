package com.watch.deepseek;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** 开机自启快捷按钮服务（侧键连击监听需常驻） */
public class BootReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
        if (Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())) {
            context.startService(new Intent(context, QuickButtonService.class));
        }
    }
}
