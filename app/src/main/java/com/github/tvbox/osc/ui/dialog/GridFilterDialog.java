package com.github.tvbox.osc.ui.dialog;

import android.content.Context;
import android.content.DialogInterface;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;

import com.chad.library.adapter.base.BaseQuickAdapter;
import com.github.tvbox.osc.R;
import com.github.tvbox.osc.bean.MovieSort;
import com.github.tvbox.osc.ui.adapter.GridFilterKVAdapter;
import com.owen.tvrecyclerview.widget.TvRecyclerView;
import com.owen.tvrecyclerview.widget.V7LinearLayoutManager;

import org.jetbrains.annotations.NotNull;

import java.util.ArrayList;
import java.util.List;

public class GridFilterDialog extends BaseDialog {
    public LinearLayout filterRoot;
    private View filterPanel;
    private Runnable onResetListener;
    private final List<GridFilterKVAdapter> internalAdapters = new ArrayList<>();

    public GridFilterDialog(@NonNull @NotNull Context context) {
        super(context);
        setCanceledOnTouchOutside(true);
        setCancelable(true);
        setContentView(R.layout.dialog_grid_filter);
        filterRoot = findViewById(R.id.filterRoot);
        filterPanel = findViewById(R.id.filterPanel);
        View btnDone = findViewById(R.id.btnFilterDone);
        if (btnDone != null) {
            btnDone.setOnClickListener(v -> dismiss());
        }
        View btnReset = findViewById(R.id.btnFilterReset);
        if (btnReset != null) {
            btnReset.setOnClickListener(v -> {
                if (onResetListener != null) {
                    onResetListener.run();
                }
            });
        }

        bindOutsideTouchDismiss();
    }

    public void setOnResetListener(Runnable listener) {
        this.onResetListener = listener;
    }

    public interface Callback {
        void change();
    }

    public void setOnDismiss(Callback callback) {
        setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override
            public void onDismiss(DialogInterface dialogInterface) {
                if (selectChange) {
                    callback.change();
                }
            }
        });
    }

    public void setData(MovieSort.SortData sortData) {
        filterRoot.removeAllViews();
        internalAdapters.clear();
        ArrayList<MovieSort.SortFilter> filters = sortData.filters;
        for (MovieSort.SortFilter filter : filters) {
            View line = LayoutInflater.from(getContext()).inflate(R.layout.item_grid_filter, filterRoot, false);
            ((TextView) line.findViewById(R.id.filterName)).setText(filter.name);
            TvRecyclerView gridView = line.findViewById(R.id.mFilterKv);
            gridView.setHasFixedSize(true);
            gridView.setLayoutManager(new V7LinearLayoutManager(getContext(), 0, false));
            GridFilterKVAdapter filterKVAdapter = new GridFilterKVAdapter();
            gridView.setAdapter(filterKVAdapter);
            final String key = filter.key;
            ArrayList<String> values = new ArrayList<>(filter.values.keySet());
            ArrayList<String> keys = new ArrayList<>(filter.values.values());
            filterKVAdapter.setOptions(values, keys, sortData.filterSelect.get(key));
            filterKVAdapter.setOnItemClickListener(new BaseQuickAdapter.OnItemClickListener() {
                @Override
                public void onItemClick(BaseQuickAdapter adapter, View view, int position) {
                    selectChange = true;
                    String filterSelect = sortData.filterSelect.get(key);
                    String newKey = filterKVAdapter.getKeyAt(position);
                    if (newKey == null) return;
                    if (filterSelect == null || !filterSelect.equals(newKey)) {
                        sortData.filterSelect.put(key, newKey);
                        filterKVAdapter.setSelectedKey(newKey);
                    } else {
                        sortData.filterSelect.remove(key);
                        filterKVAdapter.setSelectedKey(null);
                    }
                }
            });
            internalAdapters.add(filterKVAdapter);
            filterRoot.addView(line);
        }
        setOnResetListener(() -> {
            selectChange = true;
            sortData.filterSelect.clear();
            for (GridFilterKVAdapter a : internalAdapters) {
                a.setSelectedKey(null);
            }
        });
    }

    private boolean selectChange = false;

    public void show() {
        selectChange = false;
        super.show();
        Window window = getWindow();
        if (window != null) {
            window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            WindowManager.LayoutParams layoutParams = window.getAttributes();
            layoutParams.gravity = Gravity.BOTTOM;
            layoutParams.width = ViewGroup.LayoutParams.MATCH_PARENT;
            layoutParams.height = ViewGroup.LayoutParams.MATCH_PARENT;
            layoutParams.dimAmount = 0.5f;
            window.getDecorView().setPadding(0, 0, 0, 0);
            window.setAttributes(layoutParams);
        }
    }

    private void bindOutsideTouchDismiss() {
        View rootView = findViewById(R.id.root);
        rootView.setOnTouchListener(new View.OnTouchListener() {
            @Override
            public boolean onTouch(View v, MotionEvent event) {
                if (isTouchInsideFilter(event)) {
                    return false;
                }
                if (event.getAction() == MotionEvent.ACTION_UP) {
                    dismiss();
                    return true;
                }
                return event.getAction() == MotionEvent.ACTION_DOWN
                        || event.getAction() == MotionEvent.ACTION_MOVE
                        || event.getAction() == MotionEvent.ACTION_CANCEL;
            }
        });
    }

    private boolean isTouchInsideFilter(MotionEvent event) {
        View target = filterPanel != null ? filterPanel : filterRoot;
        return event.getX() >= target.getLeft()
                && event.getX() <= target.getRight()
                && event.getY() >= target.getTop()
                && event.getY() <= target.getBottom();
    }

    private void requestFirstFilterFocus() {
        filterRoot.postDelayed(new Runnable() {
            @Override
            public void run() {
                View target = findFocusableChild(filterRoot);
                if (target != null) {
                    target.requestFocus();
                }
            }
        }, 100);
    }

    private View findFocusableChild(View view) {
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                View child = findFocusableChild(group.getChildAt(i));
                if (child != null) {
                    return child;
                }
            }
        }
        return view.isFocusable() ? view : null;
    }

}
