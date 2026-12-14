package com.github.tvbox.osc.ui.dialog;

import android.content.Context;
import android.content.DialogInterface;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.TextView;

import androidx.annotation.NonNull;

import com.chad.library.adapter.base.BaseQuickAdapter;
import com.github.tvbox.osc.R;
import com.github.tvbox.osc.bean.Movie;
import com.github.tvbox.osc.event.RefreshEvent;
import com.github.tvbox.osc.ui.adapter.QuickSearchAdapter;
import com.github.tvbox.osc.ui.adapter.SearchWordAdapter;
import com.owen.tvrecyclerview.widget.TvRecyclerView;
import com.owen.tvrecyclerview.widget.V7LinearLayoutManager;

import org.greenrobot.eventbus.EventBus;
import org.greenrobot.eventbus.Subscribe;
import org.greenrobot.eventbus.ThreadMode;
import org.jetbrains.annotations.NotNull;

import java.util.ArrayList;
import java.util.List;

public class QuickSearchDialog extends BaseDialog {
    private static final long EMPTY_TIMEOUT_MS = 6000L;

    private SearchWordAdapter searchWordAdapter;
    private QuickSearchAdapter searchAdapter;
    private TvRecyclerView mGridView;
    private TvRecyclerView mGridViewWord;
    private TextView tvQuickSearchState;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable emptyHintRunnable = new Runnable() {
        @Override
        public void run() {
            if (searchAdapter != null && searchAdapter.getData().isEmpty() && tvQuickSearchState != null) {
                tvQuickSearchState.setText("暂未找到相关结果，可点击上方关键词重搜");
                tvQuickSearchState.setVisibility(View.VISIBLE);
            }
        }
    };

    public QuickSearchDialog(@NonNull @NotNull Context context) {
        super(context, R.style.CustomDialogStyleDim);
        setCanceledOnTouchOutside(true);
        setCancelable(true);
        setContentView(R.layout.dialog_quick_search);
        init(context);
    }

    @Subscribe(threadMode = ThreadMode.MAIN)
    public void refresh(RefreshEvent event) {
        if (event.type == RefreshEvent.TYPE_QUICK_SEARCH) {
            if (event.obj != null) {
                List<Movie.Video> data = (List<Movie.Video>) event.obj;
                if (!data.isEmpty()) {
                    searchAdapter.addData(data);
                }
            }
            updateStateView();
        } else if (event.type == RefreshEvent.TYPE_QUICK_SEARCH_WORD) {
            if (event.obj != null) {
                List<String> data = (List<String>) event.obj;
                searchWordAdapter.setNewData(data);
            }
        }
    }

    private void updateStateView() {
        if (tvQuickSearchState == null || searchAdapter == null) return;
        if (!searchAdapter.getData().isEmpty()) {
            handler.removeCallbacks(emptyHintRunnable);
            tvQuickSearchState.setVisibility(View.GONE);
        } else {
            tvQuickSearchState.setVisibility(View.VISIBLE);
        }
    }

    private void showSearchingState(String text) {
        handler.removeCallbacks(emptyHintRunnable);
        if (tvQuickSearchState != null) {
            tvQuickSearchState.setText(text);
            tvQuickSearchState.setVisibility(View.VISIBLE);
        }
        handler.postDelayed(emptyHintRunnable, EMPTY_TIMEOUT_MS);
    }

    private void init(Context context) {
        EventBus.getDefault().register(this);
        setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override
            public void onDismiss(DialogInterface dialog) {
                cleanup();
            }
        });
        View btnClose = findViewById(R.id.btnClose);
        if (btnClose != null) {
            btnClose.setOnClickListener(v -> dismiss());
        }
        tvQuickSearchState = findViewById(R.id.tvQuickSearchState);
        mGridView = findViewById(R.id.mGridView);
        searchAdapter = new QuickSearchAdapter();
        mGridView.setHasFixedSize(true);
        // lite
        mGridView.setLayoutManager(new V7LinearLayoutManager(getContext(), 1, false));
        mGridView.setAdapter(searchAdapter);
        searchAdapter.setOnItemClickListener(new BaseQuickAdapter.OnItemClickListener() {
            @Override
            public void onItemClick(BaseQuickAdapter adapter, View view, int position) {
                Movie.Video video = searchAdapter.getData().get(position);
                EventBus.getDefault().post(new RefreshEvent(RefreshEvent.TYPE_QUICK_SEARCH_SELECT, video));
                dismiss();
            }
        });
        searchAdapter.setNewData(new ArrayList<>());
        searchWordAdapter = new SearchWordAdapter();
        mGridViewWord = findViewById(R.id.mGridViewWord);
        mGridViewWord.setAdapter(searchWordAdapter);
        mGridViewWord.setLayoutManager(new V7LinearLayoutManager(context, 0, false));
        searchWordAdapter.setOnItemClickListener(new BaseQuickAdapter.OnItemClickListener() {
            @Override
            public void onItemClick(BaseQuickAdapter adapter, View view, int position) {
                String word = searchWordAdapter.getData().get(position);
                searchAdapter.getData().clear();
                searchAdapter.notifyDataSetChanged();
                showSearchingState("正在搜索「" + word + "」…");
                EventBus.getDefault().post(new RefreshEvent(RefreshEvent.TYPE_QUICK_SEARCH_WORD_CHANGE, word));
            }
        });
        searchWordAdapter.setNewData(new ArrayList<>());
        showSearchingState("正在搜索其他数据源…");
    }

    @Override
    protected void onStop() {
        cleanup();
        super.onStop();
    }

    private void cleanup() {
        handler.removeCallbacks(emptyHintRunnable);
        if (EventBus.getDefault().isRegistered(this)) {
            EventBus.getDefault().unregister(this);
        }
    }
}
