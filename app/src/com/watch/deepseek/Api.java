package com.watch.deepseek;

import android.content.Context;

import java.util.List;

/** 统一聊天入口：仅官方账号模式，直接转发到 DeepSeekWeb（chat.deepseek.com 移植协议）。 */
public final class Api {

    public interface CB {
        void onDelta(String piece);   // UI 线程回调，增量文本
        void onDone();                // 成功结束
        void onError(String message); // 失败
        void onStatus(String status); // 阶段提示（如「安全验证中」），不进正文
    }

    /** 发送一轮对话。history 中最后一条带 photo 的 user 消息会以图片块上传。 */
    public static void chat(Context ctx, List<ChatStore.Msg> history, CB cb) {
        DeepSeekWeb.chat(ctx, history, cb);
    }
}
