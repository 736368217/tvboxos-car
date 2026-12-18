package com.github.tvbox.osc.ui.dialog;

import android.content.Context;
import android.graphics.Typeface;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.core.content.ContextCompat;

import com.github.tvbox.osc.R;

/**
 * 设置类弹窗的统一外壳：与 App 原有弹窗（「指定搜索源」等）共用同一套底板、
 * 标题字号、行背景与底部按钮，避免自绘弹窗风格跑偏。
 */
class SettingSheetDialog extends BaseDialog {

    private final TextView title;
    private TextView close;
    protected final ScrollView scroll;
    protected final LinearLayout rows;
    /** 车机/遥控常把一次按下派发成两次点击，按视图做防抖，避免一次点击跳两档或连开两个弹窗。 */
    private final java.util.WeakHashMap<View, Long> lastClickByView = new java.util.WeakHashMap<>();
    /** 本弹窗 show() 的时刻；同一次按下的第二次派发会落在刚打开的弹窗上，必须忽略。 */
    private long shownAtMs;

    SettingSheetDialog(@NonNull Context context, String titleText) {
        super(context);
        setContentView(R.layout.dialog_setting_sheet);
        setCanceledOnTouchOutside(true);
        title = findViewById(R.id.title);
        title.setText(titleText);
        scroll = findViewById(R.id.scroll);
        rows = findViewById(R.id.rows);
        close = findViewById(R.id.close);
        close.setOnClickListener(v -> { if (acceptClick(v)) dismiss(); });
    }

    protected void setTitleText(String text) {
        if (title != null) title.setText(text);
    }

    protected void clearRows() {
        if (rows != null) rows.removeAllViews();
    }

    /** 重建行列表并保留当前滚动位置，避免切换开关时跳回顶部。 */
    protected void rebuildRowsPreservingScroll(Runnable builder) {
        final int savedScrollY = scroll != null ? scroll.getScrollY() : 0;
        clearRows();
        if (builder != null) {
            builder.run();
        }
        if (scroll != null && savedScrollY > 0) {
            scroll.post(() -> {
                if (scroll != null) {
                    scroll.scrollTo(0, savedScrollY);
                }
            });
        }
    }

    /** 添加分组小标题，便于在长设置面板中区分功能模块。 */
    protected TextView addSectionHeader(String headerTitle) {
        TextView header = new TextView(getContext());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        int topMargin = rows.getChildCount() > 0
                ? getContext().getResources().getDimensionPixelSize(R.dimen.vs_14)
                : getContext().getResources().getDimensionPixelSize(R.dimen.vs_2);
        int bottomMargin = getContext().getResources().getDimensionPixelSize(R.dimen.vs_2);
        int sidePadding = getContext().getResources().getDimensionPixelSize(R.dimen.vs_6);
        lp.topMargin = topMargin;
        lp.bottomMargin = bottomMargin;
        header.setLayoutParams(lp);
        header.setPadding(sidePadding, 0, sidePadding, 0);
        header.setText(headerTitle);
        header.setTextColor(ContextCompat.getColor(getContext(), R.color.car_section_header));
        header.setTextSize(TypedValue.COMPLEX_UNIT_PX,
                getContext().getResources().getDimension(R.dimen.ts_16));
        header.setTypeface(Typeface.DEFAULT);
        header.setFocusable(false);
        header.setClickable(false);
        rows.addView(header);
        return header;
    }

    /** 可点击的设置行：左名称、右当前值。 */
    protected TextView addRow(String name, String value, View.OnClickListener click) {
        return addRow(name, null, value, click);
    }

    /** 可点击的设置行：左名称+可选说明副标题、右当前值。 */
    protected TextView addRow(String name, String description, String value, View.OnClickListener click) {
        LinearLayout row = (LinearLayout) LayoutInflater.from(getContext())
                .inflate(R.layout.item_dialog_setting_row, rows, false);
        ((TextView) row.findViewById(R.id.name)).setText(name);
        TextView descView = row.findViewById(R.id.description);
        if (descView != null) {
            if (!TextUtils.isEmpty(description)) {
                descView.setText(description);
                descView.setVisibility(View.VISIBLE);
            } else {
                descView.setVisibility(View.GONE);
            }
        }
        TextView valueView = row.findViewById(R.id.value);
        updateRowValue(valueView, value);
        if (click != null) {
            row.setOnClickListener(v -> {
                long dt = android.os.SystemClock.uptimeMillis() - shownAtMs;
                boolean accepted = acceptClick(v);
                // 车机现场的诊断入口：同一行若出现 dt 极小的两次点击，即证明「一次按下被派发两次」。
                android.util.Log.i("CarSheet", "row " + name + " dt=" + dt
                        + " accepted=" + accepted + " class=" + getClass().getSimpleName());
                if (!accepted) return;
                click.onClick(v);
            });
        } else {
            row.setFocusable(false);
            row.setClickable(false);
        }
        rows.addView(row);
        return valueView;
    }

    /** 原地更新行右侧状态文案，保持沉稳纯白/柔和灰白对比。 */
    protected void updateRowValue(TextView valueView, String value) {
        if (valueView == null) return;
        String text = value == null ? "" : value;
        valueView.setText(text);
        if (isMutedValue(text)) {
            valueView.setTextColor(ContextCompat.getColor(getContext(), R.color.car_text_muted));
            valueView.setTypeface(Typeface.DEFAULT);
        } else {
            valueView.setTextColor(ContextCompat.getColor(getContext(), R.color.dialog_text_primary));
            valueView.setTypeface(Typeface.DEFAULT);
        }
    }

    private static boolean isActiveValue(String text) {
        if (TextUtils.isEmpty(text)) return false;
        return "已开启".equals(text)
                || "开启".equals(text)
                || "已打开".equals(text)
                || "显示".equals(text)
                || "是".equals(text)
                || text.startsWith("已开启")
                || text.startsWith("录制中")
                || text.startsWith("已接管");
    }

    private static boolean isMutedValue(String text) {
        if (TextUtils.isEmpty(text)) return false;
        return "已关闭".equals(text)
                || "关闭".equals(text)
                || "隐藏".equals(text)
                || "跟随系统".equals(text)
                || "否".equals(text)
                || "未开启".equals(text)
                || "不可用".equals(text)
                || "未知".equals(text)
                || text.startsWith("已关闭")
                || text.startsWith("未开启")
                || text.startsWith("未授权");
    }

    /**
     * 可勾选的行：右侧显示当前选中项的「✓」。
     *
     * <p>用于把二级弹窗压平进一层 —— 例如「返回组件」直接列出
     * 关闭/边缘拉出/悬浮球/边缘滑动 四项，点哪项就是哪项，不再先开弹窗再选。</p>
     */
    protected com.github.tvbox.osc.ui.dialog.SettingSheetDialog.OptionRow addOption(
            String name, boolean selected, View.OnClickListener click) {
        LinearLayout row = (LinearLayout) LayoutInflater.from(getContext())
                .inflate(R.layout.item_dialog_setting_row, rows, false);
        TextView nameView = row.findViewById(R.id.name);
        TextView descView = row.findViewById(R.id.description);
        if (descView != null) {
            descView.setVisibility(View.GONE);
        }
        TextView valueView = row.findViewById(R.id.value);
        valueView.setVisibility(View.GONE);
        OptionRow optionRow = new OptionRow(row, nameView, name);
        optionRow.setSelected(selected);
        if (click != null) {
            row.setOnClickListener(v -> {
                long dt = android.os.SystemClock.uptimeMillis() - shownAtMs;
                boolean accepted = acceptClick(v);
                android.util.Log.i("CarSheet", "option " + name + " dt=" + dt
                        + " accepted=" + accepted + " class=" + getClass().getSimpleName());
                if (!accepted) return;
                click.onClick(v);
            });
        }
        rows.addView(row);
        return optionRow;
    }

    /** {@link #addOption} 返回的句柄：用于原地刷新选中态。 */
    static final class OptionRow {
        final LinearLayout row;
        final TextView name;
        final String label;

        OptionRow(LinearLayout row, TextView name, String label) {
            this.row = row;
            this.name = name;
            this.label = label;
        }

        void setSelected(boolean selected) {
            row.setSelected(selected);
            name.setText(selected ? "✓ " + label : label);
            name.setTextColor(ContextCompat.getColor(row.getContext(), R.color.dialog_text_primary));
            name.setTypeface(selected ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
        }
    }

    /**
     * 取宿主 Activity。BaseDialog 用的是 {@code Dialog(context, styleRes)} 构造，
     * Android 会把传入的 context 包成 ContextThemeWrapper，所以 {@code getContext() instanceof Activity}
     * 恒为 false —— 必须逐层解包，否则拿到 null、设置写进 Hawk 却从不刷新正在运行的返回组件。
     */
    protected android.app.Activity ownerActivity() {
        android.content.Context context = getContext();
        while (context instanceof android.content.ContextWrapper) {
            if (context instanceof android.app.Activity) return (android.app.Activity) context;
            context = ((android.content.ContextWrapper) context).getBaseContext();
        }
        return context instanceof android.app.Activity ? (android.app.Activity) context : null;
    }

    protected void setCloseText(String text) {
        if (close != null) close.setText(text);
    }

    private static final java.util.Map<Class<?>, java.lang.ref.WeakReference<SettingSheetDialog>> ACTIVE_SHEETS =
            new java.util.HashMap<>();

    private void removeFromActiveSheets() {
        Class<?> cls = getClass();
        java.lang.ref.WeakReference<SettingSheetDialog> ref = ACTIVE_SHEETS.get(cls);
        if (ref != null && ref.get() == this) {
            ACTIVE_SHEETS.remove(cls);
        }
    }

    /**
     * 同一个设置类弹窗只允许存在一个同类实例，避免车机重复派发点击时叠出多层。
     * 只替换同类：父弹窗（高级设置）打开子弹窗（返回组件）时不能被顶掉。
     */
    @Override
    public void show() {
        Class<?> cls = getClass();
        java.lang.ref.WeakReference<SettingSheetDialog> ref = ACTIVE_SHEETS.get(cls);
        SettingSheetDialog previous = ref == null ? null : ref.get();
        if (previous != null && previous != this && previous.isShowing()) {
            previous.dismiss();
        }
        super.show();
        shownAtMs = android.os.SystemClock.uptimeMillis();
        ACTIVE_SHEETS.put(cls, new java.lang.ref.WeakReference<>(this));
    }

    @Override
    public void dismiss() {
        removeFromActiveSheets();
        super.dismiss();
    }

    @Override
    protected void onStop() {
        removeFromActiveSheets();
        super.onStop();
    }

    /**
     * 丢弃两类重复点击：
     * 1) 弹窗刚打开就收到的点击 —— 这是触发本弹窗的那一次按下的第二次派发，落在首行会直接把开关改回原值，
     *    表现就是「点什么都没反应 / 开关永远是关闭」；
     * 2) 同一视图 400ms 内的第二次点击。
     */
    private boolean acceptClick(View v) {
        long now = android.os.SystemClock.uptimeMillis();
        if (now - shownAtMs < 120L) return false;
        if (v != null) {
            Long last = lastClickByView.get(v);
            if (last != null && now - last < 400L) return false;
            lastClickByView.put(v, now);
        }
        return true;
    }
}
