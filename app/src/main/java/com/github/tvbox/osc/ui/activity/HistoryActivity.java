package com.github.tvbox.osc.ui.activity;

import android.os.Bundle;
import android.view.View;
import android.view.animation.DecelerateInterpolator;
import android.widget.TextView;

import androidx.recyclerview.widget.RecyclerView;

import com.chad.library.adapter.base.BaseQuickAdapter;
import com.github.tvbox.osc.R;
import com.github.tvbox.osc.api.ApiConfig;
import com.github.tvbox.osc.base.BaseActivity;
import com.github.tvbox.osc.bean.SourceBean;
import com.github.tvbox.osc.bean.VodInfo;
import com.github.tvbox.osc.cache.RoomDataManger;
import com.github.tvbox.osc.event.RefreshEvent;
import com.github.tvbox.osc.ui.adapter.HistoryAdapter;
import com.github.tvbox.osc.ui.dialog.ConfirmClearDialog;
import com.github.tvbox.osc.util.FastClickCheckUtil;
import com.github.tvbox.osc.util.HawkConfig;
import com.orhanobut.hawk.Hawk;
import com.owen.tvrecyclerview.widget.TvRecyclerView;
import com.owen.tvrecyclerview.widget.V7GridLayoutManager;

import org.greenrobot.eventbus.EventBus;
import org.greenrobot.eventbus.Subscribe;
import org.greenrobot.eventbus.ThreadMode;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * @author pj567
 * @date :2021/1/7
 * @description:
 */
public class HistoryActivity extends BaseActivity {
    private static final ExecutorService HISTORY_IO_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "history-db-io");
        t.setDaemon(true);
        return t;
    });
    private TextView tvDelete;
    private TextView tvClear;
    private TextView tvDelTip;
    private TextView tvEmpty;
    private TvRecyclerView mGridView;
    private HistoryAdapter mHistoryAdapter;
    /** Kept solely for ConfirmClearDialog compatibility; cleared in onDestroy() to prevent leaks. */
    public static HistoryAdapter historyAdapter;
    private boolean delMode = false;
    private boolean skipFirstResumeLoad = false;
    private final AtomicInteger loadSeq = new AtomicInteger(0);

    @Override
    protected int getLayoutResID() {
        return R.layout.activity_history;
    }

    @Override
    protected boolean shouldRefreshAutoSize() {
        return true;
    }

    @Override
    protected void init() {
        HawkConfig.hotVodDelete = false;
        initView();
        skipFirstResumeLoad = true;
        initData();
    }

    private void toggleDelMode() {
        delMode = !delMode;
        HawkConfig.hotVodDelete = delMode;
        if (mHistoryAdapter != null) {
            mHistoryAdapter.notifyDataSetChanged();
        }
        if (tvDelete != null) {
            tvDelete.setText(delMode ? "完成" : "管理");
            tvDelete.setSelected(delMode);
        }
        if (tvDelTip != null) {
            tvDelTip.setVisibility(delMode ? View.VISIBLE : View.GONE);
        }
    }

    private void updateEmptyState() {
        if (tvEmpty == null || mHistoryAdapter == null) return;
        boolean empty = mHistoryAdapter.getData().isEmpty();
        tvEmpty.setVisibility(empty ? View.VISIBLE : View.GONE);
        if (empty && delMode) {
            toggleDelMode();
        }
    }

    private void initView() {
        EventBus.getDefault().register(this);
        tvDelete = findViewById(R.id.tvDelete);
        tvClear = findViewById(R.id.tvClear);
        tvDelTip = findViewById(R.id.tvDelTip);
        tvEmpty = findViewById(R.id.tvEmpty);
        mGridView = findViewById(R.id.mGridView);
        mGridView.setHasFixedSize(true);
        mGridView.setLayoutManager(new V7GridLayoutManager(this.mContext, isBaseOnWidth() ? 5 : 6));
        mHistoryAdapter = new HistoryAdapter();
        historyAdapter = mHistoryAdapter;
        mHistoryAdapter.registerAdapterDataObserver(new RecyclerView.AdapterDataObserver() {
            @Override
            public void onChanged() {
                updateEmptyState();
            }

            @Override
            public void onItemRangeRemoved(int positionStart, int itemCount) {
                updateEmptyState();
            }
        });
        mGridView.setAdapter(mHistoryAdapter);
        tvDelete.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                FastClickCheckUtil.check(v);
                toggleDelMode();
            }
        });
        tvClear.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                FastClickCheckUtil.check(v);
                ConfirmClearDialog dialog = new ConfirmClearDialog(mContext, "History");
                dialog.show();
            }
        });
        mGridView.setOnInBorderKeyEventListener(new TvRecyclerView.OnInBorderKeyEventListener() {
            @Override
            public boolean onInBorderKeyEvent(int direction, View focused) {
                if (direction == View.FOCUS_UP) {
                    tvDelete.setFocusable(true);
                    tvClear.setFocusable(true);
                    tvDelete.requestFocus();
                }
                return false;
            }
        });
        mGridView.setOnItemListener(new TvRecyclerView.OnItemListener() {
            @Override
            public void onItemPreSelected(TvRecyclerView parent, View itemView, int position) {
                if (itemView != null) {
                    itemView.animate().scaleX(1.0f).scaleY(1.0f).setDuration(120).setInterpolator(new DecelerateInterpolator()).start();
                }
            }

            @Override
            public void onItemSelected(TvRecyclerView parent, View itemView, int position) {
                if (itemView != null) {
                    itemView.animate().scaleX(1.04f).scaleY(1.04f).setDuration(120).setInterpolator(new DecelerateInterpolator()).start();
                }
            }

            @Override
            public void onItemClick(TvRecyclerView parent, View itemView, int position) {

            }
        });
        mHistoryAdapter.setOnItemClickListener(new BaseQuickAdapter.OnItemClickListener() {
            @Override
            public void onItemClick(BaseQuickAdapter adapter, View view, int position) {
                FastClickCheckUtil.check(view);
                if (position < 0 || position >= mHistoryAdapter.getData().size()) return;
                VodInfo vodInfo = mHistoryAdapter.getData().get(position);

                if (vodInfo != null) {
                    if (delMode) {
                        mHistoryAdapter.remove(position);
                        updateEmptyState();
                        HISTORY_IO_EXECUTOR.execute(() -> RoomDataManger.deleteVodRecord(vodInfo.sourceKey, vodInfo));
                    } else {
                        Bundle bundle = new Bundle();
                        bundle.putString("id", vodInfo.id);
                        bundle.putString("sourceKey", vodInfo.sourceKey);
                        SourceBean sourceBean = ApiConfig.get().getSource(vodInfo.sourceKey);
                        if (sourceBean != null) {
                            bundle.putString("title", vodInfo.name);
                            bundle.putString("picture", vodInfo.pic);
                            jumpActivity(DetailActivity.class, bundle);
                        } else {
                            bundle.putString("title", vodInfo.name);
                            if (Hawk.get(HawkConfig.FAST_SEARCH_MODE, true)) {
                                jumpActivity(FastSearchActivity.class, bundle);
                            } else {
                                jumpActivity(SearchActivity.class, bundle);
                            }
                        }
                    }
                }
            }
        });
        mHistoryAdapter.setOnItemLongClickListener(new BaseQuickAdapter.OnItemLongClickListener() {
            @Override
            public boolean onItemLongClick(BaseQuickAdapter adapter, View view, int position) {
                if (position < 0 || position >= mHistoryAdapter.getData().size()) return true;
                VodInfo vodInfo = mHistoryAdapter.getData().get(position);
                if (vodInfo != null) {
                    Bundle bundle = new Bundle();
                    bundle.putString("title", vodInfo.name);
                    if (Hawk.get(HawkConfig.FAST_SEARCH_MODE, true)) {
                        jumpActivity(FastSearchActivity.class, bundle);
                    } else {
                        jumpActivity(SearchActivity.class, bundle);
                    }
                }
                return true;
            }
        });
    }

    private void initData() {
        final int seq = loadSeq.incrementAndGet();
        HISTORY_IO_EXECUTOR.execute(() -> {
            List<VodInfo> allVodRecord = RoomDataManger.getAllVodRecord(100);
            List<VodInfo> vodInfoList = new ArrayList<>();
            if (allVodRecord != null) {
                for (VodInfo vodInfo : allVodRecord) {
                    if (vodInfo.playNote != null && !vodInfo.playNote.isEmpty()) {
                        vodInfo.note = "上次看到" + vodInfo.playNote;
                    }
                    vodInfoList.add(vodInfo);
                }
            }
            if (isFinishing() || isDestroyed() || seq != loadSeq.get()) return;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed() || seq != loadSeq.get() || mHistoryAdapter == null) return;
                mHistoryAdapter.setNewData(vodInfoList);
                updateEmptyState();
                // r68：点进历史记录时，对「之前没封面的旧记录」重新向站源取一次详情/搜索，
                // 拿到 pic 就写回数据库并落盘；成功后通过 RefreshEvent 自动刷新本页。
                com.github.tvbox.osc.cache.HistoryCoverRepair.repairMissing(HistoryActivity.this, vodInfoList);
            });
        });
    }

    @Subscribe(threadMode = ThreadMode.MAIN)
    public void refresh(RefreshEvent event) {
        if (event.type == RefreshEvent.TYPE_HISTORY_REFRESH) {
            initData();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (skipFirstResumeLoad) {
            skipFirstResumeLoad = false;
            return;
        }
        // 从详情页返回、桌面切回都重新读一次历史：新封面写库后立即生效。
        initData();
    }

    @Override
    protected void onDestroy() {
        HawkConfig.hotVodDelete = false;
        loadSeq.incrementAndGet();
        if (historyAdapter == mHistoryAdapter) {
            historyAdapter = null;
        }
        super.onDestroy();
        if (EventBus.getDefault().isRegistered(this)) {
            EventBus.getDefault().unregister(this);
        }
    }

    @Override
    public void onBackPressed() {
        if (delMode) {
            toggleDelMode();
            return;
        }
        super.onBackPressed();
    }
}
