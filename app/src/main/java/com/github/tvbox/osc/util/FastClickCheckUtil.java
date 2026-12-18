package com.github.tvbox.osc.util;

import android.os.Handler;
import android.os.Looper;
import android.view.View;

import java.lang.ref.WeakReference;

/**
 * 防连点工具：复用主线程 Handler + WeakReference，避免每次点击都新建 Handler 并持有 View/Activity 引用。
 */
public class FastClickCheckUtil {
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    /**
     * 相同视图点击必须间隔0.5s才能有效
     *
     * @param view 目标视图
     */
    public static void check(View view) {
        check(view, 500);
    }

    /**
     * 设置间隔点击规则，配置间隔点击时长
     *
     * @param view  目标视图
     * @param mills 点击间隔时间（毫秒）
     */
    public static void check(final View view, int mills) {
        if (view == null) return;
        view.setClickable(false);
        final WeakReference<View> ref = new WeakReference<>(view);
        MAIN.postDelayed(new Runnable() {
            @Override
            public void run() {
                View target = ref.get();
                if (target != null) {
                    target.setClickable(true);
                }
            }
        }, mills);
    }
}