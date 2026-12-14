package com.github.tvbox.osc.ui.activity;

import android.content.Intent;
import android.os.Bundle;
import android.view.View;
import android.view.animation.DecelerateInterpolator;
import android.widget.TextView;

import androidx.recyclerview.widget.RecyclerView;

import com.chad.library.adapter.base.BaseQuickAdapter;
import com.github.tvbox.osc.R;
import com.github.tvbox.osc.api.ApiConfig;
import com.github.tvbox.osc.base.BaseActivity;
import com.github.tvbox.osc.cache.RoomDataManger;
import com.github.tvbox.osc.cache.VodCollect;
import com.github.tvbox.osc.event.RefreshEvent;
import com.github.tvbox.osc.ui.adapter.CollectAdapter;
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

public class CollectActivity extends BaseActivity {
    private static final ExecutorService COLLECT_IO_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "collect-db-io");
        t.setDaemon(true);
        return t;
    });
    private TextView tvDelete;
    private TextView tvClear;
    private TextView tvDelTip;
    private TextView tvEmpty;
    private TvRecyclerView mGridView;
    private CollectAdapter mCollectAdapter;
    /** Kept solely for ConfirmClearDialog compatibility; cleared in onDestroy() to prevent leaks. */
    public static CollectAdapter collectAdapter;
    private boolean delMode = false;
    private final AtomicInteger loadSeq = new AtomicInteger(0);

    @Override
    protected int getLayoutResID() {
        return R.layout.activity_collect;
    }

    @Override
    protected void init() {
        HawkConfig.hotVodDelete = false;
        initView();
        initData();
    }

    private void toggleDelMode() {
        delMode = !delMode;
        HawkConfig.hotVodDelete = delMode;
        if (mCollectAdapter != null) {
            mCollectAdapter.notifyDataSetChanged();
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
        if (tvEmpty == null || mCollectAdapter == null) return;
        boolean empty = mCollectAdapter.getData().isEmpty();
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
        mCollectAdapter = new CollectAdapter();
        collectAdapter = mCollectAdapter;
        mCollectAdapter.registerAdapterDataObserver(new RecyclerView.AdapterDataObserver() {
            @Override
            public void onChanged() {
                updateEmptyState();
            }

            @Override
            public void onItemRangeRemoved(int positionStart, int itemCount) {
                updateEmptyState();
            }
        });
        mGridView.setAdapter(mCollectAdapter);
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
                ConfirmClearDialog dialog = new ConfirmClearDialog(mContext, "Collect");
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
        mCollectAdapter.setOnItemClickListener(new BaseQuickAdapter.OnItemClickListener() {
            @Override
            public void onItemClick(BaseQuickAdapter adapter, View view, int position) {
                FastClickCheckUtil.check(view);
                if (position < 0 || position >= mCollectAdapter.getData().size()) return;
                VodCollect vodInfo = mCollectAdapter.getData().get(position);
                if (vodInfo != null) {
                    if (delMode) {
                        mCollectAdapter.remove(position);
                        updateEmptyState();
                        final int collectId = vodInfo.getId();
                        COLLECT_IO_EXECUTOR.execute(() -> RoomDataManger.deleteVodCollect(collectId));
                    } else {
                        if (ApiConfig.get().getSource(vodInfo.sourceKey) != null) {
                            Bundle bundle = new Bundle();
                            bundle.putString("id", vodInfo.vodId);
                            bundle.putString("sourceKey", vodInfo.sourceKey);
                            bundle.putString("title", vodInfo.name);
                            bundle.putString("picture", vodInfo.pic);
                            bundle.putBoolean("collect", true);
                            jumpActivity(DetailActivity.class, bundle);
                        } else {
                            Intent newIntent = new Intent(mContext, SearchActivity.class);
                            newIntent.putExtra("title", vodInfo.name);
                            newIntent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
                            startActivity(newIntent);
                        }
                    }
                }
            }
        });
        mCollectAdapter.setOnItemLongClickListener(new BaseQuickAdapter.OnItemLongClickListener() {
            @Override
            public boolean onItemLongClick(BaseQuickAdapter adapter, View view, int position) {
                if (position < 0 || position >= mCollectAdapter.getData().size()) return true;
                VodCollect vodInfo = mCollectAdapter.getData().get(position);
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
        COLLECT_IO_EXECUTOR.execute(() -> {
            List<VodCollect> allVodRecord = RoomDataManger.getAllVodCollect();
            List<VodCollect> vodInfoList = new ArrayList<>();
            if (allVodRecord != null) {
                vodInfoList.addAll(allVodRecord);
            }
            if (isFinishing() || isDestroyed() || seq != loadSeq.get()) return;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed() || seq != loadSeq.get() || mCollectAdapter == null) return;
                mCollectAdapter.setNewData(vodInfoList);
                updateEmptyState();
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
    protected void onDestroy() {
        HawkConfig.hotVodDelete = false;
        loadSeq.incrementAndGet();
        if (collectAdapter == mCollectAdapter) {
            collectAdapter = null;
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