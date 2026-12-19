package com.github.tvbox.osc.ui.fragment;

import android.annotation.SuppressLint;
import android.content.Intent;
import android.os.Bundle;
import android.view.View;
import android.view.animation.DecelerateInterpolator;
import android.widget.LinearLayout;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.lifecycle.Observer;
import androidx.lifecycle.ViewModelProvider;

import com.chad.library.adapter.base.BaseQuickAdapter;
import com.github.tvbox.osc.R;
import com.github.tvbox.osc.api.ApiConfig;
import com.github.tvbox.osc.base.BaseLazyFragment;
import com.github.tvbox.osc.bean.Movie;
import com.github.tvbox.osc.bean.VodInfo;
import com.github.tvbox.osc.cache.RoomDataManger;
import com.github.tvbox.osc.event.ServerEvent;
import com.github.tvbox.osc.ui.activity.CollectActivity;
import com.github.tvbox.osc.ui.activity.DetailActivity;
import com.github.tvbox.osc.ui.activity.FastSearchActivity;
import com.github.tvbox.osc.ui.activity.HistoryActivity;
import com.github.tvbox.osc.ui.activity.LivePlayActivity;
import com.github.tvbox.osc.ui.activity.PushActivity;
import com.github.tvbox.osc.ui.activity.SearchActivity;
import com.github.tvbox.osc.ui.activity.SettingActivity;
import com.github.tvbox.osc.ui.activity.TransferActivity;
import com.github.tvbox.osc.ui.adapter.HomeHotVodAdapter;
import com.github.tvbox.osc.util.FastClickCheckUtil;
import com.github.tvbox.osc.util.HawkConfig;
import com.github.tvbox.osc.util.ImgUtil;
import com.github.tvbox.osc.util.ScreenUtils;
import com.github.tvbox.osc.util.UA;
import com.github.tvbox.osc.viewmodel.SourceViewModel;
import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.lzy.okgo.OkGo;
import com.lzy.okgo.callback.AbsCallback;
import com.lzy.okgo.model.Response;
import com.orhanobut.hawk.Hawk;
import com.owen.tvrecyclerview.widget.TvRecyclerView;
import com.owen.tvrecyclerview.widget.V7GridLayoutManager;
import com.owen.tvrecyclerview.widget.V7LinearLayoutManager;

import org.greenrobot.eventbus.EventBus;
import org.greenrobot.eventbus.Subscribe;
import org.greenrobot.eventbus.ThreadMode;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * @author pj567
 * @date :2021/3/9
 * @description:
 */
public class UserFragment extends BaseLazyFragment implements View.OnClickListener {
    private static final String TAG_USER_HOT_DOUBAN = "user_hot_douban";
    private static final ExecutorService HISTORY_IO_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "user-history-io");
        t.setDaemon(true);
        return t;
    });
    private LinearLayout tvLive;
    private LinearLayout tvSearch;
    private LinearLayout tvSetting;
    private LinearLayout tvTransfer;
    private LinearLayout tvHistory;
    private LinearLayout tvCollect;
    private LinearLayout tvPush;
    private HomeHotVodAdapter homeHotVodAdapter;
    private List<Movie.Video> homeSourceRec;
    private TvRecyclerView tvHotList;
    private SourceViewModel sourceViewModel;
    private int cardSizeAttempts;
    private Boolean lastRecGridStyle = null;
    private int lastRecSpanCount = -1;
    private final AtomicInteger historyLoadSeq = new AtomicInteger(0);

    public static UserFragment newInstance() {
        return new UserFragment();
    }

    public static UserFragment newInstance(List<Movie.Video> recVod) {
        return new UserFragment().setArguments(recVod);
    }

    public UserFragment setArguments(List<Movie.Video> recVod) {
        this.homeSourceRec = recVod;
        return this;
    }

    @SuppressLint("NotifyDataSetChanged")
    public boolean isHotDeleteMode() {
        return homeHotVodAdapter != null && homeHotVodAdapter.isDeleteMode();
    }

    public void exitHotDeleteMode() {
        if (homeHotVodAdapter != null) {
            homeHotVodAdapter.setDeleteMode(false);
        }
    }

    public void notifyHotAdapterChanged() {
        if (homeHotVodAdapter != null) {
            homeHotVodAdapter.setDeleteMode(false);
            homeHotVodAdapter.notifyDataSetChanged();
        }
    }

    public boolean canScrollHotListUp() {
        return tvHotList != null && tvHotList.canScrollVertically(-1);
    }

    public void scrollHotListToTop() {
        if (tvHotList != null) {
            tvHotList.scrollToPosition(0);
        }
    }

    public void setHotVodData(List<Movie.Video> videos) {
        if (homeHotVodAdapter != null) {
            homeHotVodAdapter.setNewData(videos != null ? videos : new ArrayList<>());
        }
    }

    private boolean isFragmentUnavailable() {
        return !isAdded() || getActivity() == null || getActivity().isFinishing() || getActivity().isDestroyed();
    }

    @Override
    protected void onFragmentResume() {
        super.onFragmentResume();
        if (tvHotList != null) {
            boolean isGrid = Hawk.get(HawkConfig.HOME_REC_STYLE, false);
            int spanCount = 5;
            if (isGrid && style != null && Hawk.get(HawkConfig.HOME_REC, HawkConfig.DEFAULT_HOME_REC) == 1) {
                spanCount = ImgUtil.spanCountByStyle(style, spanCount);
            }
            tvHotList.setVisibility(View.VISIBLE);
            boolean needLayoutManager = tvHotList.getLayoutManager() == null
                    || lastRecGridStyle == null
                    || lastRecGridStyle != isGrid
                    || (isGrid && lastRecSpanCount != spanCount);
            if (needLayoutManager) {
                if (isGrid) {
                    tvHotList.setHasFixedSize(true);
                    tvHotList.setLayoutManager(new V7GridLayoutManager(this.mContext, spanCount));
                } else {
                    tvHotList.setLayoutManager(new V7LinearLayoutManager(this.mContext, V7LinearLayoutManager.HORIZONTAL, false));
                }
                lastRecGridStyle = isGrid;
                lastRecSpanCount = isGrid ? spanCount : 1;
            }
            int paddingLeft = -tvHotList.mHorizontalSpacingWithMargins / 2 + getResources().getDimensionPixelSize(R.dimen.vs_6);
            int paddingTop = getResources().getDimensionPixelSize(R.dimen.vs_20);
            int paddingRight = -tvHotList.mHorizontalSpacingWithMargins / 2 + getResources().getDimensionPixelSize(R.dimen.vs_6);
            int paddingBottom = getResources().getDimensionPixelSize(R.dimen.vs_20);
            tvHotList.setPadding(paddingLeft, paddingTop, paddingRight, paddingBottom);
        }
        if (Hawk.get(HawkConfig.HOME_REC, HawkConfig.DEFAULT_HOME_REC) == 2) {
            loadRecentHistoryAsync();
        }
        applyEntryVisibility();
        if (tvHotList != null) tvHotList.post(this::applyHotCardSize);
    }

    private void loadRecentHistoryAsync() {
        final int seq = historyLoadSeq.incrementAndGet();
        HISTORY_IO_EXECUTOR.execute(() -> {
            List<VodInfo> allVodRecord = RoomDataManger.getAllVodRecord(20);
            List<Movie.Video> vodList = new ArrayList<>();
            if (allVodRecord != null) {
                for (VodInfo vodInfo : allVodRecord) {
                    Movie.Video vod = new Movie.Video();
                    vod.id = vodInfo.id;
                    vod.sourceKey = vodInfo.sourceKey;
                    vod.name = vodInfo.name;
                    vod.pic = vodInfo.pic;
                    if (vodInfo.playNote != null && !vodInfo.playNote.isEmpty()) {
                        vod.note = "上次看到" + vodInfo.playNote;
                    }
                    vodList.add(vod);
                }
            }
            if (isFragmentUnavailable() || seq != historyLoadSeq.get()) return;
            androidx.fragment.app.FragmentActivity activity = getActivity();
            if (activity == null) return;
            activity.runOnUiThread(() -> {
                if (isFragmentUnavailable() || seq != historyLoadSeq.get() || homeHotVodAdapter == null) return;
                homeHotVodAdapter.setNewData(vodList);
            });
        });
    }

    @Override
    protected int getLayoutResID() {
        return R.layout.fragment_user;
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);
        TvRecyclerView hotList = view.findViewById(R.id.tvHotList);
        if (hotList != null) {
            if (hotList.getLayoutManager() == null) {
                hotList.setLayoutManager(new V7LinearLayoutManager(mContext, V7LinearLayoutManager.HORIZONTAL, false));
                lastRecGridStyle = false;
                lastRecSpanCount = 1;
            }
            if (hotList.getAdapter() == null) {
                homeHotVodAdapter = new HomeHotVodAdapter(null, "");
                hotList.setAdapter(homeHotVodAdapter);
            }
        }
    }

    private void jumpSearch(Movie.Video vod) {
        Intent newIntent;
        if (Hawk.get(HawkConfig.FAST_SEARCH_MODE, true)) {
            newIntent = new Intent(mContext, FastSearchActivity.class);
        } else {
            newIntent = new Intent(mContext, SearchActivity.class);
        }
        newIntent.putExtra("title", vod.name);
        newIntent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        mActivity.startActivity(newIntent);
    }

    private ImgUtil.Style style;
    @Override
    protected void init() {
        EventBus.getDefault().register(this);
        sourceViewModel = new ViewModelProvider(this).get(SourceViewModel.class);
        tvLive = findViewById(R.id.tvLive);
        tvSearch = findViewById(R.id.tvSearch);
        tvSetting = findViewById(R.id.tvSetting);
        tvTransfer = findViewById(R.id.tvTransfer);
        tvTransfer.setVisibility(ScreenUtils.isTv(mContext) ? View.VISIBLE : View.GONE);
        tvCollect = findViewById(R.id.tvFavorite);
        tvHistory = findViewById(R.id.tvHistory);
        tvPush = findViewById(R.id.tvPush);
        tvLive.setOnClickListener(this);
        tvSearch.setOnClickListener(this);
        tvSetting.setOnClickListener(this);
        // 长按「设置」= 首页入口自定义；单击仍是进入设置页。
        tvSetting.setOnLongClickListener(v -> {
            new com.github.tvbox.osc.ui.dialog.HomeEntryDialog(getContext(),
                    this::applyEntryVisibility).show();
            return true;
        });
        tvTransfer.setOnClickListener(this);
        tvHistory.setOnClickListener(this);
        tvPush.setOnClickListener(this);
        tvCollect.setOnClickListener(this);
        tvLive.setOnFocusChangeListener(focusChangeListener);
        tvSearch.setOnFocusChangeListener(focusChangeListener);
        tvSetting.setOnFocusChangeListener(focusChangeListener);
        tvTransfer.setOnFocusChangeListener(focusChangeListener);
        tvHistory.setOnFocusChangeListener(focusChangeListener);
        tvPush.setOnFocusChangeListener(focusChangeListener);
        tvCollect.setOnFocusChangeListener(focusChangeListener);
        tvHotList = findViewById(R.id.tvHotList);
        if (Hawk.get(HawkConfig.HOME_REC, HawkConfig.DEFAULT_HOME_REC) == 1 && homeSourceRec!=null) {
            style=ImgUtil.initStyle();
        }
        String tvRate="";
        if(Hawk.get(HawkConfig.HOME_REC, HawkConfig.DEFAULT_HOME_REC) == 0){
            tvRate="豆瓣热播";
        }else if(Hawk.get(HawkConfig.HOME_REC, HawkConfig.DEFAULT_HOME_REC) == 1){
          tvRate= homeSourceRec!=null?"站点推荐":"豆瓣热播";
        }
        homeHotVodAdapter = new HomeHotVodAdapter(style,tvRate);
        homeHotVodAdapter.setOnItemClickListener(new BaseQuickAdapter.OnItemClickListener() {
            @Override
            public void onItemClick(BaseQuickAdapter adapter, View view, int position) {
                if (ApiConfig.get().getSourceBeanList().isEmpty()) {
                    Toast.makeText(getActivity(), "还没有配置数据源，请到 设置 → 配置地址 填入接口", Toast.LENGTH_LONG).show();
                    return;
                }
                Movie.Video vod = ((Movie.Video) adapter.getItem(position));

                if (Hawk.get(HawkConfig.HOME_REC, HawkConfig.DEFAULT_HOME_REC) == 1 && homeSourceRec != null && vod.action != null) {
                    sourceViewModel.action(vod.sourceKey, vod.action);
                    return;
                }

                if ((vod.id != null && !vod.id.isEmpty()) && (Hawk.get(HawkConfig.HOME_REC, HawkConfig.DEFAULT_HOME_REC) == 2) && homeHotVodAdapter.isDeleteMode()) {
                    homeHotVodAdapter.remove(position);
                    final String delSourceKey = vod.sourceKey;
                    final String delId = vod.id;
                    HISTORY_IO_EXECUTOR.execute(() -> {
                        VodInfo vodInfo = RoomDataManger.getVodInfo(delSourceKey, delId);
                        if (vodInfo != null) {
                            RoomDataManger.deleteVodRecord(delSourceKey, vodInfo);
                        }
                    });
                    Toast.makeText(mContext, "已删除当前记录", Toast.LENGTH_SHORT).show();
                } else if (vod.id != null && vod.id.startsWith("msearch:")) {
                    jumpSearch(vod);
                } else {
                    Bundle bundle = new Bundle();
                    bundle.putString("id", vod.id);
                    bundle.putString("sourceKey", vod.sourceKey);
                    bundle.putString("title", vod.name);
                    bundle.putString("picture", vod.pic);
                    jumpActivity(DetailActivity.class, bundle);
                }
            }
        });
        
        homeHotVodAdapter.setOnItemLongClickListener(new BaseQuickAdapter.OnItemLongClickListener() {
            @SuppressLint("NotifyDataSetChanged")
            @Override
            public boolean onItemLongClick(BaseQuickAdapter adapter, View view, int position) {
                if (ApiConfig.get().getSourceBeanList().isEmpty()) return false;
                Movie.Video vod = ((Movie.Video) adapter.getItem(position));
                // Additional Check if : Home Rec 0=豆瓣, 1=推荐, 2=历史
                assert vod != null;
                if (vod.id != null && vod.id.startsWith("msearch:")) {
                    Bundle bundle = new Bundle();
                    bundle.putString("id", vod.id);
                    bundle.putString("sourceKey", vod.sourceKey);
                    bundle.putString("title", vod.name);
                    bundle.putString("picture", vod.pic);
                    jumpActivity(DetailActivity.class, bundle);
                } else if ((vod.id != null && !vod.id.isEmpty()) && (Hawk.get(HawkConfig.HOME_REC, HawkConfig.DEFAULT_HOME_REC) == 2)) {
                    homeHotVodAdapter.setDeleteMode(!homeHotVodAdapter.isDeleteMode());
                } else {
                    Bundle bundle = new Bundle();
                    bundle.putString("title", vod.name);
                    jumpActivity(FastSearchActivity.class, bundle);                    
                }
                return true;
            }    
        });

        tvHotList.setOnItemListener(new TvRecyclerView.OnItemListener() {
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
        tvHotList.setAdapter(homeHotVodAdapter);

        initHomeHotVod(homeHotVodAdapter);
        applyEntryVisibility();
        tvHotList.post(this::applyHotCardSize);
        sourceViewModel.actionResult.observe(this, new Observer<JSONObject>() {
            @Override
            public void onChanged(JSONObject jsonObject) {
                if (jsonObject == null) return;
                String msg = jsonObject.optString("msg");
                if (!msg.isEmpty()) Toast.makeText(getContext(), msg, Toast.LENGTH_SHORT).show();
            }
        });
    }

    /** 首页中间入口按用户配置显示；「设置」始终保留，避免把自己锁在门外。 */
    private void applyEntryVisibility() {
        if (tvHistory == null) return;
        tvHistory.setVisibility(entryEnabled(HawkConfig.HOME_ENTRY_HISTORY) ? View.VISIBLE : View.GONE);
        tvLive.setVisibility(entryEnabled(HawkConfig.HOME_ENTRY_LIVE) ? View.VISIBLE : View.GONE);
        tvSearch.setVisibility(entryEnabled(HawkConfig.HOME_ENTRY_SEARCH) ? View.VISIBLE : View.GONE);
        tvPush.setVisibility(entryEnabled(HawkConfig.HOME_ENTRY_PUSH) ? View.VISIBLE : View.GONE);
        tvCollect.setVisibility(entryEnabled(HawkConfig.HOME_ENTRY_FAVORITE) ? View.VISIBLE : View.GONE);
        tvSetting.setVisibility(View.VISIBLE);
    }

    private static boolean entryEnabled(String key) {
        Object value = Hawk.get(key, true);
        if (value instanceof Boolean) return (Boolean) value;
        String text = String.valueOf(value);
        return !"false".equalsIgnoreCase(text) && !"0".equals(text);
    }

    /**
     * 按首页剩余空间算封面尺寸：整张卡（含底部标题）必须落在列表可视区内，
     * 同时单卡宽度不超过屏宽 1/3，保证一屏至少三张。
     * 之前直接用「页面高度 - 列表顶部」，布局未完成时会把整页高度当成可用高度，
     * 结果标题被顶到屏幕外，这里补上布局就绪判断与上限。
     */
    private void applyHotCardSize() {
        View root = getView();
        if (root == null || tvHotList == null || homeHotVodAdapter == null) return;
        if (Hawk.get(HawkConfig.HOME_REC_STYLE, false)) return;
        int parentHeight = root.getHeight();
        int parentWidth = root.getWidth();
        if (parentHeight <= 0 || parentWidth <= 0) return;

        int listTop = tvHotList.getTop();
        if (listTop <= 0) {
            if (cardSizeAttempts < 4) {
                cardSizeAttempts++;
                tvHotList.postDelayed(this::applyHotCardSize, 120);
            }
            return;
        }
        cardSizeAttempts = 0;

        int listPadding = tvHotList.getPaddingTop() + tvHotList.getPaddingBottom();
        int safety = getResources().getDimensionPixelSize(R.dimen.vs_12);
        int available = parentHeight - listTop - listPadding - safety;
        if (available <= 0) return;

        float ratio = homeHotVodAdapter.getCardRatio();
        if (ratio <= 0f) ratio = .67f;
        int minHeight = getResources().getDimensionPixelSize(R.dimen.vs_240);
        int maxHeight = Math.round(parentHeight * .66f);
        int cardHeight = Math.min(Math.max(minHeight, available), maxHeight);
        int cardWidth = Math.round(cardHeight * ratio);
        int maxWidth = Math.round(parentWidth / 3.1f);
        if (cardWidth > maxWidth) {
            cardWidth = maxWidth;
            cardHeight = Math.round(cardWidth / ratio);
        }
        homeHotVodAdapter.setCardSizePx(cardWidth, cardHeight);
    }

    private void initHomeHotVod(HomeHotVodAdapter adapter) {
        if (Hawk.get(HawkConfig.HOME_REC, HawkConfig.DEFAULT_HOME_REC) == 1) {
            if (homeSourceRec != null) {
                adapter.setNewData(homeSourceRec);
                return;
            }
        } else if (Hawk.get(HawkConfig.HOME_REC, HawkConfig.DEFAULT_HOME_REC) == 2) {
            return;
        }
        setDouBanData(adapter);
    }

    private void setDouBanData(HomeHotVodAdapter adapter) {
        try {
            Calendar cal = Calendar.getInstance();
            int year = cal.get(Calendar.YEAR);
            int month = cal.get(Calendar.MONTH) + 1;
            int day = cal.get(Calendar.DATE);
            String today = String.format("%d%d%d", year, month, day);
            String requestDay = Hawk.get("home_hot_day", "");
            if (requestDay.equals(today)) {
                String json = Hawk.get("home_hot", "");
                if (!json.isEmpty()) {
                    ArrayList<Movie.Video> hotMovies = loadHots(json);
                    if (hotMovies != null && hotMovies.size() > 0) {
                        adapter.setNewData(hotMovies);
                        return;
                    }
                }
            }
            String doubanUrl = "https://movie.douban.com/j/new_search_subjects?sort=U&range=0,10&tags=&playable=1&start=0&year_range=" + year + "," + year;
            OkGo.<String>get(doubanUrl)
                    .tag(TAG_USER_HOT_DOUBAN)
                    .headers("User-Agent", UA.randomOne())
                    .execute(new AbsCallback<String>() {
                        @Override
                        public void onSuccess(Response<String> response) {
                            String netJson = response != null ? response.body() : null;
                            if (netJson == null || netJson.isEmpty()) return;
                            Hawk.put("home_hot_day", today);
                            Hawk.put("home_hot", netJson);
                            ArrayList<Movie.Video> parsed = loadHots(netJson);
                            if (isFragmentUnavailable() || mActivity == null) return;
                            mActivity.runOnUiThread(new Runnable() {
                                @Override
                                public void run() {
                                    if (isFragmentUnavailable()) return;
                                    adapter.setNewData(parsed);
                                }
                            });
                        }

                        @Override
                        public String convertResponse(okhttp3.Response response) throws Throwable {
                            return response.body() != null ? response.body().string() : "";
                        }
                    });
        } catch (Throwable th) {
            th.printStackTrace();
        }
    }

    private ArrayList<Movie.Video> loadHots(String json) {
        ArrayList<Movie.Video> result = new ArrayList<>();
        try {
            JsonObject infoJson = new Gson().fromJson(json, JsonObject.class);
            JsonArray array = infoJson.getAsJsonArray("data");
            int limit = Math.min(array.size(), 25);
            for (int i = 0; i < limit; i++) {  // 改用索引循环
                JsonElement ele = array.get(i);
                JsonObject obj = ele.getAsJsonObject();
                Movie.Video vod = new Movie.Video();
                vod.name = obj.get("title").getAsString();
                vod.note = obj.get("rate").getAsString();
                if (!vod.note.isEmpty()) vod.note += " 分";
                vod.pic = obj.get("cover").getAsString()
                        + "@User-Agent=" + UA.randomOne()
                        + "@Referer=https://www.douban.com/";

                result.add(vod);
            }
        } catch (Throwable th) {

        }
        return result;
    }

    private View.OnFocusChangeListener focusChangeListener = new View.OnFocusChangeListener() {
        @Override
        public void onFocusChange(View v, boolean hasFocus) {
            if (hasFocus)
                v.animate().scaleX(1.04f).scaleY(1.04f).setDuration(120).setInterpolator(new DecelerateInterpolator()).start();
            else
                v.animate().scaleX(1.0f).scaleY(1.0f).setDuration(120).setInterpolator(new DecelerateInterpolator()).start();
        }
    };

    @Override
    public void onClick(View v) {
    	
    	// takagen99: Remove Delete Mode
        if (homeHotVodAdapter != null) {
            homeHotVodAdapter.setDeleteMode(false);
        }
    
        FastClickCheckUtil.check(v);
        if (v.getId() == R.id.tvLive) {
            jumpActivity(LivePlayActivity.class);
        } else if (v.getId() == R.id.tvSearch) {
            jumpActivity(SearchActivity.class);
        } else if (v.getId() == R.id.tvSetting) {
            jumpActivity(SettingActivity.class);
        } else if (v.getId() == R.id.tvTransfer) {
            jumpActivity(TransferActivity.class);
        } else if (v.getId() == R.id.tvHistory) {
            jumpActivity(HistoryActivity.class);
        } else if (v.getId() == R.id.tvPush) {
            jumpActivity(PushActivity.class);
        } else if (v.getId() == R.id.tvFavorite) {
            jumpActivity(CollectActivity.class);
        }
    }

    @Subscribe(threadMode = ThreadMode.MAIN)
    public void server(ServerEvent event) {
        if (event.type == ServerEvent.SERVER_CONNECTION) {
        }
    }

    @Override
    public void onDestroy() {
        OkGo.getInstance().cancelTag(TAG_USER_HOT_DOUBAN);
        historyLoadSeq.incrementAndGet();
        super.onDestroy();
        if (EventBus.getDefault().isRegistered(this)) {
            EventBus.getDefault().unregister(this);
        }
    }
}
