package com.github.tvbox.osc.ui.activity;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.util.TypedValue;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.AccelerateInterpolator;
import android.view.animation.DecelerateInterpolator;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.constraintlayout.widget.ConstraintLayout;
import androidx.lifecycle.Observer;
import androidx.lifecycle.ViewModelProvider;
import androidx.recyclerview.widget.DiffUtil;
import androidx.recyclerview.widget.RecyclerView;
import androidx.viewpager.widget.ViewPager;

import com.github.tvbox.osc.R;
import com.github.tvbox.osc.api.ApiConfig;
import com.github.tvbox.osc.base.BaseActivity;
import com.github.tvbox.osc.cache.PlaybackSession;
import com.github.tvbox.osc.cache.PlaybackSessionPolicy;
import com.github.tvbox.osc.ui.activity.DetailActivity;
import com.github.tvbox.osc.base.BaseLazyFragment;
import com.github.tvbox.osc.bean.AbsSortXml;
import com.github.tvbox.osc.bean.Movie;
import com.github.tvbox.osc.bean.MovieSort;
import com.github.tvbox.osc.bean.SourceBean;
import com.github.tvbox.osc.event.RefreshEvent;
import com.github.tvbox.osc.server.ControlManager;
import com.github.tvbox.osc.ui.adapter.HomePageAdapter;
import com.github.tvbox.osc.ui.adapter.SelectDialogAdapter;
import com.github.tvbox.osc.ui.adapter.SortAdapter;
import com.github.tvbox.osc.ui.dialog.SelectDialog;
import com.github.tvbox.osc.ui.dialog.TipDialog;
import com.github.tvbox.osc.ui.fragment.GridFragment;
import com.github.tvbox.osc.ui.fragment.UserFragment;
import com.github.tvbox.osc.ui.tv.widget.DefaultTransformer;
import com.github.tvbox.osc.ui.tv.widget.FixedSpeedScroller;
import com.github.tvbox.osc.ui.tv.widget.NoScrollViewPager;
import com.github.tvbox.osc.util.AppManager;
import com.github.tvbox.osc.util.DefaultConfig;
import com.github.tvbox.osc.util.FastClickCheckUtil;
import com.github.tvbox.osc.util.FileUtils;
import com.github.tvbox.osc.util.HawkConfig;
import com.github.tvbox.osc.util.LOG;
import com.github.tvbox.osc.util.MD5;
import com.github.tvbox.osc.viewmodel.SourceViewModel;
import com.orhanobut.hawk.Hawk;
import com.owen.tvrecyclerview.widget.TvRecyclerView;
import com.owen.tvrecyclerview.widget.V7GridLayoutManager;
import com.owen.tvrecyclerview.widget.V7LinearLayoutManager;

import org.greenrobot.eventbus.EventBus;
import org.greenrobot.eventbus.Subscribe;
import org.greenrobot.eventbus.ThreadMode;
import org.jetbrains.annotations.NotNull;

import java.io.File;
import java.lang.reflect.Field;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

import me.jessyan.autosize.utils.AutoSizeUtils;

public class HomeActivity extends BaseActivity {
    private LinearLayout topLayout;
    private LinearLayout contentLayout;
    private TextView tvDate;
    private TextView tvName;
    private TvRecyclerView mGridView;
    private NoScrollViewPager mViewPager;
    private SourceViewModel sourceViewModel;
    private SortAdapter sortAdapter;
    private HomePageAdapter pageAdapter;
    private View currentView;
    private final List<BaseLazyFragment> fragments = new ArrayList<>();
    private boolean isDownOrUp = false;
    private boolean sortChange = false;
    private int currentSelected = 0;
    private int sortFocused = 0;
    public View sortFocusView = null;
    private String loadingSourceKey;
    private String previousHomeName;
    private SourceBean previousHomeSource;
    private boolean homeSortLoading = false;
    private boolean refreshHomeRec = false;
    private String renderedCacheSourceKey = null;
    private final java.util.concurrent.atomic.AtomicBoolean clearingCache = new java.util.concurrent.atomic.AtomicBoolean(false);
    private static final java.util.concurrent.ExecutorService HOME_IO_EXECUTOR = java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "home-io");
        t.setDaemon(true);
        return t;
    });
    private final Handler mHandler = new Handler();
    private final SimpleDateFormat clockFormat = new SimpleDateFormat("yyyy/MM/dd  E  HH:mm", Locale.CHINA);
    private final Date clockDate = new Date();
    private final Runnable autoUpdateCheckRunnable = () -> {
        if (isActivityUnavailable()) return;
        com.github.tvbox.osc.update.UpdateDialog.checkSilently(HomeActivity.this);
    };
    private long mExitTime = 0;
    private boolean eventBusRegistered = false;
    private final Runnable mRunnable = new Runnable() {
        @SuppressLint("SetTextI18n")
        @Override
        public void run() {
            if (isActivityUnavailable() || tvDate == null) return;
            long now = System.currentTimeMillis();
            clockDate.setTime(now);
            tvDate.setText(clockFormat.format(clockDate));
            long delayMs = 60_000L - (now % 60_000L) + 50L;
            mHandler.postDelayed(this, delayMs);
        }
    };
    private final Runnable refreshTopInfoTextSizeRunnable = new Runnable() {
        @Override
        public void run() {
            if (isActivityUnavailable()) return;
            refreshTopInfoTextSize();
        }
    };
    private final Runnable refreshTopLayoutRunnable = new Runnable() {
        @Override
        public void run() {
            if (topLayout == null || isActivityUnavailable()) {
                return;
            }
            // Re-apply persistent visible top bar once final display metrics are settled.
            hideSysBar();
            ViewGroup.MarginLayoutParams params = (ViewGroup.MarginLayoutParams) topLayout.getLayoutParams();
            params.topMargin = AutoSizeUtils.mm2px(HomeActivity.this, 8.0f);
            params.height = AutoSizeUtils.mm2px(HomeActivity.this, 60.0f);
            topLayout.setLayoutParams(params);
            topLayout.setAlpha(1.0f);
            refreshTopInfoTextSize();
            topLayout.requestLayout();
        }
    };

    @Override
    protected int getLayoutResID() {
        return R.layout.activity_home;
    }

    @Override
    protected boolean shouldRefreshAutoSize() {
        return true;
    }

    boolean useCacheConfig = true;

    @Override
    protected void init() {
        EventBus.getDefault().register(this);
        eventBusRegistered = true;
        ControlManager.get().startServer();
        initView();
        initViewModel();
        // Cache-first: the parsed subscription is shown immediately; a background refresh only
        // replaces it when the remote file actually changed.
        useCacheConfig = true;
        Intent intent = getIntent();
        if (intent != null && intent.getExtras() != null) {
            Bundle bundle = intent.getExtras();
            useCacheConfig = bundle.getBoolean("useCache", true);
        }
        initData();
        scheduleUpdateCheck();
    }

    /**
     * 启动后立即发起静默检查更新（800ms 让首帧先完成渲染，不再等 5 秒、也不受 6 小时跨进程节流阻塞）。
     */
    private void scheduleUpdateCheck() {
        mHandler.removeCallbacks(autoUpdateCheckRunnable);
        mHandler.postDelayed(autoUpdateCheckRunnable, 800);
    }

    private void initView() {
        this.topLayout = findViewById(R.id.topLayout);
        this.tvDate = findViewById(R.id.tvDate);
        this.tvName = findViewById(R.id.tvName);
        this.contentLayout = findViewById(R.id.contentLayout);
        this.mGridView = findViewById(R.id.mGridView);
        this.mViewPager = findViewById(R.id.mViewPager);
        this.sortAdapter = new SortAdapter();
        this.mGridView.setLayoutManager(new V7LinearLayoutManager(this.mContext, 0, false));
        this.mGridView.setSpacingWithMargins(0, AutoSizeUtils.mm2px(this.mContext, 10.0f));
        this.mGridView.setAdapter(this.sortAdapter);
        sortAdapter.registerAdapterDataObserver(new RecyclerView.AdapterDataObserver() {
            @Override
            public void onChanged() {
                mGridView.post(() -> {
                    if (isActivityUnavailable() || mGridView == null || mGridView.getLayoutManager() == null) {
                        return;
                    }
                    View firstChild = mGridView.getLayoutManager().findViewByPosition(0);
                    if (firstChild != null) {
                        mGridView.setSelectedPosition(0);
                        firstChild.setSelected(true);
                    }
                });
            }
        });
        this.mGridView.setOnItemListener(new TvRecyclerView.OnItemListener() {
            public void onItemPreSelected(TvRecyclerView tvRecyclerView, View view, int position) {
                if (view != null && !HomeActivity.this.isDownOrUp) {
                    view.animate().scaleX(1.0f).scaleY(1.0f)
                            .setInterpolator(new DecelerateInterpolator())
                            .setDuration(120).start();
                }
            }

            public void onItemSelected(TvRecyclerView tvRecyclerView, View view, int position) {
                if (view != null) {
                    HomeActivity.this.isDownOrUp = false;
                    view.animate().scaleX(1.04f).scaleY(1.04f)
                            .setInterpolator(new DecelerateInterpolator())
                            .setDuration(120).start();
                    selectSortTab(position, view);
                }
            }

            @Override
            public void onItemClick(TvRecyclerView parent, View itemView, int position) {
                if (itemView == null || position < 0 || position >= sortAdapter.getData().size()) {
                    return;
                }
                if (currentSelected != position) {
                    selectSortTab(position, itemView);
                    return;
                }
                if (currentSelected >= 0 && currentSelected < fragments.size()) {
                    BaseLazyFragment baseLazyFragment = fragments.get(currentSelected);
                    if ((baseLazyFragment instanceof GridFragment) && !sortAdapter.getItem(position).filters.isEmpty()) {// 弹出筛选
                        ((GridFragment) baseLazyFragment).showFilter();
                    } else if (baseLazyFragment instanceof UserFragment) {
                        showSiteSwitch();
                    }
                }
            }
        });

        this.mGridView.setOnInBorderKeyEventListener(new TvRecyclerView.OnInBorderKeyEventListener() {
            public boolean onInBorderKeyEvent(int direction, View view) {
                if (direction == View.FOCUS_UP) {
                    if (sortFocused < 0 || sortFocused >= fragments.size()) return false;
                    BaseLazyFragment baseLazyFragment = fragments.get(sortFocused);
                    if (baseLazyFragment instanceof UserFragment) {
                        refreshHomeSort();
                        return true;
                    }
                    if (baseLazyFragment instanceof GridFragment) {
                        ((GridFragment) baseLazyFragment).forceRefresh();
                        return true;
                    }
                }
                if (direction != View.FOCUS_DOWN) {
                    return false;
                }
                if (sortFocused < 0 || sortFocused >= fragments.size()) return false;
                BaseLazyFragment baseLazyFragment = fragments.get(sortFocused);
                if (!(baseLazyFragment instanceof GridFragment)) {
                    return false;
                }
                return !((GridFragment) baseLazyFragment).isLoad();
            }
        });
        tvName.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                FastClickCheckUtil.check(v);
                if (dataInitOk && jarInitOk) {
                    showSiteSwitch();
                } else {
                    jumpActivity(SettingActivity.class);
                }
            }
        });
        tvName.setOnLongClickListener(new View.OnLongClickListener() {
            @Override
            public boolean onLongClick(View v) {
                if (dataInitOk && jarInitOk) {
                    if (!clearingCache.compareAndSet(false, true)) {
                        return true;
                    }
                    SourceBean homeSource = ApiConfig.get().getHomeSourceBean();
                    String jar = homeSource != null && homeSource.getJar() != null ? homeSource.getJar() : "";
                    String spider = ApiConfig.get().getSpider();
                    String jarUrl = !jar.isEmpty() ? jar : (spider != null ? spider : "");
                    String[] parts = jarUrl.split(";md5;");
                    String jarSource = parts.length > 0 ? parts[0] : "";
                    File cspCacheDir = new File(FileUtils.getFilePath() + "/csp/" + MD5.string2MD5(jarSource) + ".jar");
                    File jarCacheDir = new File(FileUtils.getCachePath() + "/jar/" + MD5.string2MD5(jarSource) + ".jar");
                    File jarFullCacheDir = new File(FileUtils.getCachePath() + "/jar/" + MD5.string2MD5(jarUrl) + ".jar");
                    Toast.makeText(mContext, "正在清除站源缓存并刷新…", Toast.LENGTH_SHORT).show();
                    HOME_IO_EXECUTOR.execute(() -> {
                        try {
                            FileUtils.deleteFile(cspCacheDir);
                            FileUtils.deleteFile(jarCacheDir);
                            FileUtils.deleteFile(jarFullCacheDir);
                            FileUtils.clearSpiderCacheFiles();
                            ApiConfig.get().clearSpiderCache();
                            refreshHome();
                        } catch (Exception e) {
                            e.printStackTrace();
                        } finally {
                            clearingCache.set(false);
                        }
                    });
                } else {
                    jumpActivity(SettingActivity.class);
                }
                return true;
            }
        });
        updateSitePillText(getString(R.string.app_name), false);
        setLoadSir(this.contentLayout);
    }

    private void selectSortTab(int position, View view) {
        if (sortAdapter == null || position < 0 || position >= sortAdapter.getData().size()) {
            return;
        }
        if (view != null) {
            this.currentView = view;
            this.sortFocusView = view;
        }
        this.sortFocused = position;
        this.sortChange = true;
        sortAdapter.setSelectedPosition(position);
        applySortTabSelection();
    }

    private void applySortTabSelection() {
        if (isActivityUnavailable() || !sortChange) {
            return;
        }
        sortChange = false;
        if (sortFocused < 0 || sortFocused >= fragments.size()) {
            return;
        }
        BaseLazyFragment baseLazyFragment = fragments.get(sortFocused);
        if (sortFocused != currentSelected) {
            currentSelected = sortFocused;
            mViewPager.setCurrentItem(sortFocused, false);
            if (baseLazyFragment instanceof GridFragment && ((GridFragment) baseLazyFragment).shouldReloadOnSelect()) {
                ((GridFragment) baseLazyFragment).forceRefresh();
            }
        } else if (baseLazyFragment instanceof GridFragment && ((GridFragment) baseLazyFragment).shouldReloadOnSelect()) {
            ((GridFragment) baseLazyFragment).forceRefresh();
        }
    }

    protected void onLoadSirReload() {
        if (isActivityUnavailable()) return;
        if (!dataInitOk || !jarInitOk) {
            initData();
        } else {
            refreshHome(false);
        }
    }


    private boolean skipNextUpdate = false;

    private void initViewModel() {
        sourceViewModel = new ViewModelProvider(this).get(SourceViewModel.class);
        sourceViewModel.sortResult.observe(this, new Observer<AbsSortXml>() {
            @Override
            public void onChanged(AbsSortXml absXml) {
                if (skipNextUpdate) {
                    skipNextUpdate = false;
                    return;
                }
                if (!homeSortLoading && loadingSourceKey == null) {
                    return;
                }
                if (absXml != null && absXml.sourceKey != null && loadingSourceKey != null && !loadingSourceKey.equals(absXml.sourceKey)) {
                    return;
                }
                SourceBean home = ApiConfig.get().getHomeSourceBean();
                String homeKey = home != null && home.getKey() != null ? home.getKey() : "";
                showSuccess();
                List<MovieSort.SortData> newSortData;
                if (absXml != null && absXml.classes != null && absXml.classes.sortList != null) {
                    newSortData = DefaultConfig.adjustSort(homeKey, absXml.classes.sortList, true);
                } else {
                    newSortData = DefaultConfig.adjustSort(homeKey, new ArrayList<>(), true);
                }
                if (home != null && absXml != null && absXml.classes != null
                        && absXml.classes.sortList != null && !absXml.classes.sortList.isEmpty()) {
                    saveHomeSortCache(home.getKey(), absXml);
                }
                boolean matchesRenderedCache = homeKey.equals(renderedCacheSourceKey)
                        && sortAdapter != null
                        && !fragments.isEmpty()
                        && isSameSortList(sortAdapter.getData(), newSortData);
                if (!matchesRenderedCache) {
                    clearHomePages();
                    updateSortData(newSortData);
                    initViewPager(absXml);
                } else {
                    renderedCacheSourceKey = null;
                }
                updateHomeRec(absXml);
                updateSitePillText(home != null ? home.getName() : null, false);
                homeSortLoading = false;
                loadingSourceKey = null;
                previousHomeName = null;
                previousHomeSource = null;
            }
        });
    }

    private boolean dataInitOk = false;
    private boolean jarInitOk = false;
    private TipDialog mConfigErrorDialog;

    private void initData() {
        if (dataInitOk && jarInitOk) {
            loadHomeSort(false);
            restorePlaybackIfNeeded();
            if (hasPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)) {
                LOG.e("有");
            } else {
                LOG.e("无");
            }
            if (!useCacheConfig && Hawk.get(HawkConfig.DEFAULT_LOAD_LIVE, false)) {
                jumpActivity(LivePlayActivity.class);
            }
            return;
        }
        tvNameAnimation();
        showLoading();
        if (dataInitOk && !jarInitOk) {
            if (!ApiConfig.get().getSpider().isEmpty()) {
                ApiConfig.get().loadJar(useCacheConfig, ApiConfig.get().getSpider(), new ApiConfig.LoadConfigCallback() {
                    @Override
                    public void success() {
                        jarInitOk = true;
                        mHandler.postDelayed(new Runnable() {
                            @Override
                            public void run() {
                                if (isActivityUnavailable()) return;
                                initData();
                            }
                        }, 50);
                    }

                    @Override
                    public void notice(String msg) {
                        mHandler.post(new Runnable() {
                            @Override
                            public void run() {
                                if (isActivityUnavailable()) return;
                                Toast.makeText(HomeActivity.this, msg, Toast.LENGTH_SHORT).show();
                            }
                        });
                    }

                    @Override
                    public void error(String msg) {
                        jarInitOk = true;
                        dataInitOk = true;
                        mHandler.postDelayed(new Runnable() {
                            @Override
                            public void run() {
                                if (isActivityUnavailable()) return;
                                Toast.makeText(HomeActivity.this, msg+" jar load err", Toast.LENGTH_SHORT).show();
                                initData();
                            }
                        },50);
                    }
                });
            }
            return;
        }
        ApiConfig.get().loadConfig(useCacheConfig, new ApiConfig.LoadConfigCallback() {
            @Override
            public void notice(String msg) {
                mHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (isActivityUnavailable()) return;
                        Toast.makeText(HomeActivity.this, msg, Toast.LENGTH_SHORT).show();
                    }
                });
            }

            @Override
            public void success() {
                dataInitOk = true;
                if (ApiConfig.get().getSpider().isEmpty()) {
                    jarInitOk = true;
                }
                mHandler.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        if (isActivityUnavailable()) return;
                        initData();
                        // r78：等订阅/站源加载完成后，再重建上次播放页，避免「没找到数据」。
                        restorePlaybackIfNeeded();
                    }
                }, 50);
            }

            @Override
            public void error(String msg) {
                if (msg.equalsIgnoreCase("-1")) {
                    mHandler.post(new Runnable() {
                        @Override
                        public void run() {
                            if (isActivityUnavailable()) return;
                            dataInitOk = true;
                            jarInitOk = true;
                            initData();
                        }
                    });
                    return;
                }
                mHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (isActivityUnavailable()) {
                            return;
                        }
                        if (mConfigErrorDialog == null)
                            mConfigErrorDialog = new TipDialog(HomeActivity.this, msg, "重试", "取消", new TipDialog.OnListener() {
                                @Override
                                public void left() {
                                    mHandler.post(new Runnable() {
                                        @Override
                                        public void run() {
                                            if (isActivityUnavailable()) return;
                                            dismissConfigErrorDialog();
                                            initData();
                                        }
                                    });
                                }

                                @Override
                                public void right() {
                                    dataInitOk = true;
                                    jarInitOk = true;
                                    mHandler.post(new Runnable() {
                                        @Override
                                        public void run() {
                                            if (isActivityUnavailable()) return;
                                            dismissConfigErrorDialog();
                                            initData();
                                        }
                                    });
                                }

                                @Override
                                public void cancel() {
                                    dataInitOk = true;
                                    jarInitOk = true;
                                    mHandler.post(new Runnable() {
                                        @Override
                                        public void run() {
                                            if (isActivityUnavailable()) return;
                                            dismissConfigErrorDialog();
                                            initData();
                                        }
                                    });
                                }
                            });
                        if (!mConfigErrorDialog.isShowing())
                            mConfigErrorDialog.show();
                    }
                });
            }
        }, this);
    }

    private void loadHomeSort(boolean keepCurrentContent) {
        SourceBean home = ApiConfig.get().getHomeSourceBean();
        homeSortLoading = keepCurrentContent;
        if (keepCurrentContent && home != null && home.getName() != null && !home.getName().isEmpty()) {
            previousHomeName = tvName.getText() == null ? null : tvName.getText().toString();
            updateSitePillText(home.getName(), true);
        } else {
            tvNameAnimation();
        }
        if (home == null) {
            loadingSourceKey = null;
            if (!keepCurrentContent) showLoading();
            sourceViewModel.getSort(null);
            return;
        }
        loadingSourceKey = home.getKey();
        if (!keepCurrentContent) {
            final String targetKey = loadingSourceKey;
            final String targetHomeName = home.getName();
            showLoading();
            HOME_IO_EXECUTOR.execute(() -> {
                final AbsSortXml cached = readHomeSortCache(targetKey);
                if (cached == null || cached.classes == null || cached.classes.sortList == null
                        || cached.classes.sortList.isEmpty()) {
                    return;
                }
                mHandler.post(() -> {
                    if (isActivityUnavailable()) return;
                    if (!Objects.equals(targetKey, loadingSourceKey)) return;
                    showSuccess();
                    clearHomePages();
                    List<MovieSort.SortData> cachedSort = DefaultConfig.adjustSort(targetKey, cached.classes.sortList, true);
                    updateSortData(cachedSort);
                    initViewPager(cached);
                    updateHomeRec(cached);
                    updateSitePillText(targetHomeName, true);
                    renderedCacheSourceKey = targetKey;
                    homeSortLoading = true;
                });
            });
        }
        sourceViewModel.getSort(loadingSourceKey);
    }

    private java.io.File homeSortCacheFile(String sourceKey) {
        String key = sourceKey == null ? "default" : sourceKey;
        return new java.io.File(getFilesDir(), "home_sort_cache_" + com.github.tvbox.osc.util.MD5.string2MD5(key) + ".json");
    }

    private boolean isSameSortList(List<MovieSort.SortData> a, List<MovieSort.SortData> b) {
        if (a == null || b == null || a.size() != b.size()) return false;
        for (int i = 0; i < a.size(); i++) {
            MovieSort.SortData sa = a.get(i);
            MovieSort.SortData sb = b.get(i);
            if (sa == null || sb == null) return false;
            if (!Objects.equals(sa.id, sb.id) || !Objects.equals(sa.name, sb.name)) {
                return false;
            }
        }
        return true;
    }

    private static final com.google.gson.Gson HOME_CACHE_GSON = new com.google.gson.Gson();

    private void saveHomeSortCache(final String sourceKey, final AbsSortXml absXml) {
        if (sourceKey == null || absXml == null) return;
        HOME_IO_EXECUTOR.execute(() -> {
            try {
                String json = HOME_CACHE_GSON.toJson(absXml);
                com.github.tvbox.osc.util.FileUtils.writeSimple(json.getBytes("UTF-8"), homeSortCacheFile(sourceKey));
            } catch (Throwable ignored) {
            }
        });
    }

    private AbsSortXml readHomeSortCache(String sourceKey) {
        try {
            java.io.File f = homeSortCacheFile(sourceKey);
            if (!f.isFile() || f.length() == 0) return null;
            byte[] data = com.github.tvbox.osc.util.FileUtils.readSimple(f);
            if (data == null || data.length == 0) return null;
            return HOME_CACHE_GSON.fromJson(new String(data, "UTF-8"), AbsSortXml.class);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private void initViewPager(AbsSortXml absXml) {
        if (sortAdapter.getData().size() > 0) {
            for (MovieSort.SortData data : sortAdapter.getData()) {
                if (data.id.equals("my0")) {
                    if (Hawk.get(HawkConfig.HOME_REC, HawkConfig.DEFAULT_HOME_REC) == 1 && absXml != null && absXml.videoList != null && absXml.videoList.size() > 0) {
                        fragments.add(UserFragment.newInstance(absXml.videoList));
                    } else {
                        fragments.add(UserFragment.newInstance(null));
                    }
                } else {
                    fragments.add(GridFragment.newInstance(data));
                }
            }
            pageAdapter = new HomePageAdapter(getSupportFragmentManager(), fragments);
            try {
                Field field = ViewPager.class.getDeclaredField("mScroller");
                field.setAccessible(true);
                FixedSpeedScroller scroller = new FixedSpeedScroller(mContext, new AccelerateInterpolator());
                field.set(mViewPager, scroller);
                scroller.setmDuration(300);
            } catch (Exception e) {
            }
            mViewPager.setPageTransformer(true, new DefaultTransformer());
            mViewPager.setAdapter(pageAdapter);
            mViewPager.setCurrentItem(currentSelected, false);
        }
    }

    private void clearHomePages() {
        renderedCacheSourceKey = null;
        mHandler.removeCallbacks(mDataRunnable);
        currentSelected = 0;
        sortFocused = 0;
        sortChange = false;
        sortFocusView = null;
        currentView = null;
        if (sortAdapter != null) {
            sortAdapter.resetSelection();
        }
        if (pageAdapter != null) {
            mViewPager.setAdapter(null);
            pageAdapter.removeAll();
            pageAdapter = null;
        } else if (!fragments.isEmpty()) {
            fragments.clear();
        }
    }

    private void updateSortData(List<MovieSort.SortData> newSortData) {
        if (newSortData == null) {
            newSortData = new ArrayList<>();
        }
        List<MovieSort.SortData> oldSortData = sortAdapter.getData();
        if (oldSortData.isEmpty()
                || newSortData.isEmpty()
                || oldSortData.get(0) == null
                || newSortData.get(0) == null
                || !"my0".equals(oldSortData.get(0).id)
                || !"my0".equals(newSortData.get(0).id)) {
            sortAdapter.setNewData(newSortData);
            return;
        }
        int oldTailCount = oldSortData.size() - 1;
        if (oldTailCount > 0) {
            oldSortData.subList(1, oldSortData.size()).clear();
            sortAdapter.notifyItemRangeRemoved(1, oldTailCount);
        }
        if (newSortData.size() > 1) {
            oldSortData.addAll(newSortData.subList(1, newSortData.size()));
            sortAdapter.notifyItemRangeInserted(1, newSortData.size() - 1);
        }
    }

    private UserFragment getUserFragment() {
        for (BaseLazyFragment fragment : fragments) {
            if (fragment instanceof UserFragment) {
                return (UserFragment) fragment;
            }
        }
        return null;
    }

    @SuppressLint("NotifyDataSetChanged")
    @Override
    public void onBackPressed() {
        // 打断加载
        if (homeSortLoading) {
            cancelHomeSortLoading();
            return;
        }
        if (isLoading()) {
            refreshEmpty();
            return;
        }
        // 如果处于 VOD 删除模式，则退出该模式并刷新界面
        if (HawkConfig.hotVodDelete) {
            HawkConfig.hotVodDelete = false;
            UserFragment uf = getUserFragment();
            if (uf != null) {
                uf.notifyHotAdapterChanged();
            }
            return;
        }

        // 检查 fragments 状态
        if (this.fragments.size() <= 0 || this.sortFocused >= this.fragments.size() || this.sortFocused < 0) {
            doExit();
            return;
        }

        BaseLazyFragment baseLazyFragment = this.fragments.get(this.sortFocused);
        if (baseLazyFragment instanceof GridFragment) {
            GridFragment grid = (GridFragment) baseLazyFragment;
            // 如果当前 Fragment 能恢复之前保存的 UI 状态，则直接返回
            if (grid.restoreView()) {
                return;
            }
            // 如果 sortFocusView 存在且没有获取焦点，则请求焦点
            if (this.sortFocusView != null && !this.sortFocusView.isFocused()) {
                this.sortFocusView.requestFocus();
            }
            // 如果当前不是第一个界面，则将列表设置到第一项
            else if (this.sortFocused != 0) {
                this.mGridView.setSelection(0);
                selectSortTab(0, null);
            } else {
                doExit();
            }
        } else if (baseLazyFragment instanceof UserFragment && ((UserFragment) baseLazyFragment).canScrollHotListUp()) {
            // 如果 UserFragment 列表可以向上滚动，则滚动到顶部
            ((UserFragment) baseLazyFragment).scrollHotListToTop();
            this.mGridView.setSelection(0);
        } else {
            doExit();
        }
    }

    private void doExit() {
        // 如果两次返回间隔小于 2000 毫秒，则退出应用
        if (System.currentTimeMillis() - mExitTime < 2000) {
            try {
                PlaybackSession.clearSync(this);
            } catch (Throwable ignored) {
            }
            AppManager.getInstance().finishAllActivity();
            unregisterEventBus();
            try {
                ControlManager.get().stopServer();
            } catch (Throwable ignored) {
            }
            try {
                com.github.tvbox.osc.diag.DiagLog.flushSync(300L);
            } catch (Throwable ignored) {
            }
            finishAffinity();
            android.os.Process.killProcess(android.os.Process.myPid());
            System.exit(0);
        } else {
            // 否则仅提示用户，再按一次退出应用
            mExitTime = System.currentTimeMillis();
            Toast.makeText(mContext, "再按一次返回键退出应用", Toast.LENGTH_SHORT).show();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshTopInfoTextSize();
        mHandler.removeCallbacks(refreshTopInfoTextSizeRunnable);
        mHandler.postDelayed(refreshTopInfoTextSizeRunnable, 350);
        mHandler.removeCallbacks(refreshTopLayoutRunnable);
        mHandler.postDelayed(refreshTopLayoutRunnable, 450);
        mHandler.post(mRunnable);
        scheduleUpdateCheck();
        restorePlaybackIfNeeded();
    }

    /** r78：从其他应用/桌面切回来，若播放页被任务栈清掉，则按持久会话重建详情页。 */
    private void restorePlaybackIfNeeded() {
        if (!dataInitOk || !jarInitOk) return;
        if (!PlaybackSessionPolicy.shouldRestore(
                PlaybackSession.isActive(this),
                !PlaybackSession.needsRestore(this),
                PlaybackSession.updated(this),
                System.currentTimeMillis(),
                12L * 60L * 60L * 1000L)) {
            return;
        }
        String source = PlaybackSession.sourceKey(this);
        String id = PlaybackSession.vodId(this);
        if (source.isEmpty() || id.isEmpty()) {
            PlaybackSession.clear(this);
            return;
        }
        Bundle bundle = new Bundle();
        bundle.putString("id", id);
        bundle.putString("sourceKey", source);
        bundle.putString("title", PlaybackSession.name(this));
        bundle.putString("picture", PlaybackSession.pic(this));
        bundle.putBoolean("restore_fullscreen", PlaybackSession.fullscreen(this));
        // r85：详情页还活着就只是「回到那个页面」，绝不重建播放。
        // 旧版无条件 startActivity，即便页面仍存活也会重走详情加载 + 起播，
        // 用户看到的就是「切回来先黑一下，然后视频突然又开播」。
        android.app.Activity alive = AppManager.getInstance().getActivity(DetailActivity.class);
        if (alive != null && !alive.isFinishing() && !alive.isDestroyed()) {
            PlaybackSession.foreground(this);
            com.github.tvbox.osc.diag.DiagLog.event("playback_restore_reuse_live_page id=" + id);
            Intent reuse = new Intent(this, DetailActivity.class);
            reuse.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            startActivity(reuse);
            return;
        }
        if (!PlaybackSession.claimRestore(this)) return;
        com.github.tvbox.osc.diag.DiagLog.event("playback_restore id=" + id
                + " position=" + PlaybackSession.position(this)
                + " full=" + PlaybackSession.fullscreen(this));
        Intent intent = new Intent(this, DetailActivity.class);
        intent.putExtras(bundle);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        startActivity(intent);
    }


    @Override
    protected void onPause() {
        super.onPause();
        mHandler.removeCallbacks(refreshTopInfoTextSizeRunnable);
        mHandler.removeCallbacks(refreshTopLayoutRunnable);
        mHandler.removeCallbacks(mRunnable);
        mHandler.removeCallbacks(autoUpdateCheckRunnable);
    }

    private void refreshTopInfoTextSize() {
        if (tvName == null || tvDate == null) {
            return;
        }
        tvName.setTextSize(TypedValue.COMPLEX_UNIT_PX, getResources().getDimension(R.dimen.ts_28));
        tvDate.setTextSize(TypedValue.COMPLEX_UNIT_PX, getResources().getDimension(R.dimen.ts_24));
    }

    @Subscribe(threadMode = ThreadMode.MAIN)
    public void refresh(RefreshEvent event) {
        if (event.type == RefreshEvent.TYPE_PUSH_URL) {
            if (ApiConfig.get().getSource("push_agent") != null) {
                Intent newIntent = new Intent(mContext, DetailActivity.class);
                newIntent.putExtra("id", (String) event.obj);
                newIntent.putExtra("sourceKey", "push_agent");
                newIntent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
                HomeActivity.this.startActivity(newIntent);
            }
        } else if (event.type == RefreshEvent.TYPE_FILTER_CHANGE) {
            showFilterIcon((int) event.obj);
        } else if (event.type == RefreshEvent.TYPE_HOME_SOURCE_CHANGE) {
            refreshHome(false);
        }
    }

    private void showFilterIcon(int count) {
        if (sortAdapter != null && currentSelected >= 0 && currentSelected < sortAdapter.getItemCount()) {
            sortAdapter.notifyItemChanged(currentSelected);
        }
        if (currentView != null) {
            boolean visible = count > 0;
            View colorIcon = currentView.findViewById(R.id.tvFilterColor);
            View plainIcon = currentView.findViewById(R.id.tvFilter);
            if (colorIcon != null) colorIcon.setVisibility(visible ? View.VISIBLE : View.GONE);
            if (plainIcon != null) plainIcon.setVisibility(visible ? View.GONE : View.VISIBLE);
        }
    }

    private final Runnable mDataRunnable = new Runnable() {
        @Override
        public void run() {
            applySortTabSelection();
        }
    };

    private long menuKeyDownTime = 0;
    private static final long LONG_PRESS_THRESHOLD = 2000; // 设置长按的阈值，单位是毫秒
    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        int keyCode = event.getKeyCode();
        if (keyCode == KeyEvent.KEYCODE_MENU) {
            if (event.getAction() == KeyEvent.ACTION_DOWN) {
                menuKeyDownTime = System.currentTimeMillis();
            } else if (event.getAction() == KeyEvent.ACTION_UP) {
                long pressDuration = System.currentTimeMillis() - menuKeyDownTime;
                if (pressDuration >= LONG_PRESS_THRESHOLD) {
                    jumpActivity(SettingActivity.class);
                } else {
                    showSiteSwitch();
                }
            }
        }
        return super.dispatchKeyEvent(event);
    }

    @Override
    protected void onDestroy() {
        dismissHomeDialogs();
        mHandler.removeCallbacksAndMessages(null);
        super.onDestroy();
        unregisterEventBus();
        if (isFinishing()) {
            ControlManager.get().stopServer();
        }
    }

    private void unregisterEventBus() {
        if (eventBusRegistered) {
            EventBus.getDefault().unregister(this);
            eventBusRegistered = false;
        }
    }

    private SelectDialog<SourceBean> mSiteSwitchDialog;

    void showSiteSwitch() {
        if (isActivityUnavailable()) return;
        List<SourceBean> sites = ApiConfig.get().getSwitchSourceBeanList();
        if (sites.isEmpty()) return;
        int select = sites.indexOf(ApiConfig.get().getHomeSourceBean());
        if (select < 0 || select >= sites.size()) select = 0;
        if (mSiteSwitchDialog == null) {
            mSiteSwitchDialog = new SelectDialog<>(HomeActivity.this);
            TvRecyclerView tvRecyclerView = mSiteSwitchDialog.findViewById(R.id.list);
            // 根据 sites 数量动态计算列数
            int spanCount = (int) Math.floor(sites.size() / 20.0);
            spanCount = Math.min(spanCount, 2);
            tvRecyclerView.setLayoutManager(new V7GridLayoutManager(mSiteSwitchDialog.getContext(), spanCount + 1));
            // 设置对话框宽度
            ConstraintLayout cl_root = mSiteSwitchDialog.findViewById(R.id.cl_root);
            ViewGroup.LayoutParams clp = cl_root.getLayoutParams();
            clp.width = AutoSizeUtils.mm2px(mSiteSwitchDialog.getContext(), 380 + 200 * spanCount);
            mSiteSwitchDialog.setTip("请选择首页数据源");
        }
        mSiteSwitchDialog.setAdapter(new SelectDialogAdapter.SelectDialogInterface<SourceBean>() {
            @Override
            public void click(SourceBean value, int pos) {
                dismissSiteSwitchDialog();
                previousHomeSource = ApiConfig.get().getHomeSourceBean();
                ApiConfig.get().setSourceBean(value);
                refreshHome(false);
            }
            @Override
            public String getDisplay(SourceBean val) {
                return val.getName();
            }
        }, new DiffUtil.ItemCallback<SourceBean>() {
            @Override
            public boolean areItemsTheSame(@NonNull SourceBean oldItem, @NonNull SourceBean newItem) {
                return oldItem == newItem;
            }
            @Override
            public boolean areContentsTheSame(@NonNull SourceBean oldItem, @NonNull SourceBean newItem) {
                return oldItem.getKey().equals(newItem.getKey());
            }
        }, sites, select);
        if (!mSiteSwitchDialog.isShowing())
            mSiteSwitchDialog.show();
    }

    private void refreshHome()
    {
        refreshHome(true);
    }

    private void refreshHomeSort() {
        refreshHomeRec = true;
        UserFragment uf = getUserFragment();
        if (uf != null) {
            uf.setHotVodData(new ArrayList<Movie.Video>());
        }
        SourceBean home = ApiConfig.get().getHomeSourceBean();
        if (home != null) {
            SourceViewModel.clearSortCache(home.getKey());
        }
        refreshHome(false);
    }

    private void updateHomeRec(AbsSortXml absXml) {
        if (!refreshHomeRec) return;
        refreshHomeRec = false;
        if (Hawk.get(HawkConfig.HOME_REC, HawkConfig.DEFAULT_HOME_REC) != 1) return;
        UserFragment uf = getUserFragment();
        if (absXml == null || absXml.videoList == null || uf == null) return;
        uf.setHotVodData(absXml.videoList);
    }

    private void refreshHome(final boolean restart)
    {
        if (Thread.currentThread() != android.os.Looper.getMainLooper().getThread()) {
            mHandler.post(new Runnable() {
                @Override
                public void run() {
                    if (isActivityUnavailable()) return;
                    refreshHome(restart);
                }
            });
            return;
        }
        if (isActivityUnavailable()) {
            return;
        }
        dismissHomeDialogs();
        if (!restart) {
            loadHomeSort(true);
            return;
        }
        Intent intent = new Intent(getApplicationContext(), HomeActivity.class);
        intent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
        Bundle bundle = new Bundle();
        bundle.putBoolean("useCache", true);
        intent.putExtras(bundle);
        HomeActivity.this.startActivity(intent);
    }

    private boolean isActivityUnavailable() {
        return isFinishing() || (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.JELLY_BEAN_MR1 && isDestroyed());
    }

    private void dismissHomeDialogs() {
        dismissConfigErrorDialog();
        dismissSiteSwitchDialog();
    }

    private void dismissConfigErrorDialog() {
        if (mConfigErrorDialog != null) {
            if (mConfigErrorDialog.isShowing()) {
                mConfigErrorDialog.dismiss();
            }
            mConfigErrorDialog = null;
        }
    }

    private void dismissSiteSwitchDialog() {
        if (mSiteSwitchDialog != null) {
            if (mSiteSwitchDialog.isShowing()) {
                mSiteSwitchDialog.dismiss();
            }
            mSiteSwitchDialog = null;
        }
    }

    private void refreshEmpty()
    {
        skipNextUpdate=true;
        showSuccess();
        cancelHomeSortLoading();
        clearHomePages();
        SourceBean home = ApiConfig.get().getHomeSourceBean();
        sortAdapter.setNewData(DefaultConfig.adjustSort(home != null ? home.getKey() : "", new ArrayList<>(), true));
        initViewPager(null);
        updateSitePillText(home != null ? home.getName() : null, false);
    }

    private void cancelHomeSortLoading() {
        homeSortLoading = false;
        loadingSourceKey = null;
        if (previousHomeSource != null) {
            ApiConfig.get().setSourceBean(previousHomeSource);
        }
        if (previousHomeName != null && !previousHomeName.isEmpty()) {
            tvName.setText(previousHomeName);
            tvName.setAlpha(1.0f);
        } else {
            SourceBean home = ApiConfig.get().getHomeSourceBean();
            updateSitePillText(home != null ? home.getName() : null, false);
        }
        previousHomeSource = null;
        previousHomeName = null;
    }

    private void updateSitePillText(String siteName, boolean loading) {
        if (tvName == null) return;
        String label = (siteName != null && !siteName.trim().isEmpty())
                ? siteName.trim()
                : getString(R.string.app_name);
        if (loading) {
            tvName.setText(label + " · 加载中…");
            tvName.setAlpha(0.75f);
        } else {
            tvName.setText(label);
            tvName.setAlpha(1.0f);
        }
    }

    private void tvNameAnimation() {
        SourceBean home = ApiConfig.get().getHomeSourceBean();
        updateSitePillText(home != null ? home.getName() : null, true);
    }

    /**
     * 车机：一次返回先把分类页回到首页分类，复用应用自身的排序切换路径，
     * 保证排序列表、ViewPager 与顶部区域同步。
     */
    @Override
    public boolean onBackButtonStepUp() {
        if (mViewPager == null || sortAdapter == null) return false;
        if (mViewPager.getCurrentItem() <= 0 && currentSelected <= 0) return false;
        try {
            mGridView.setSelectedPosition(0);
        } catch (Throwable ignored) {
        }
        selectSortTab(0, null);
        return true;
    }

    /** 首页即应用根页面：返回组件此处只提示，不主动退出应用。 */
    @Override
    public boolean onBackButtonAtRoot() {
        return true;
    }
}
