package com.github.tvbox.osc.base;

import android.app.Activity;
import android.app.Application;
import android.os.Bundle;
import androidx.multidex.MultiDexApplication;

import com.github.tvbox.osc.bean.VodInfo;
import com.github.tvbox.osc.callback.EmptyCallback;
import com.github.tvbox.osc.callback.LoadingCallback;
import com.github.tvbox.osc.data.AppDataManager;
import com.github.tvbox.osc.diag.DiagLog;
import com.github.tvbox.osc.server.ControlManager;
import com.github.tvbox.osc.util.AppManager;
import com.github.tvbox.osc.util.EpgUtil;
import com.github.tvbox.osc.util.FileUtils;
import com.github.tvbox.osc.util.HawkConfig;
import com.github.tvbox.osc.util.LOG;
import com.github.tvbox.osc.util.OkGoHelper;
import com.github.tvbox.osc.util.PlayerHelper;
import com.kingja.loadsir.core.LoadSir;
import com.orhanobut.hawk.Hawk;
import com.whl.quickjs.android.QuickJSLoader;
import com.github.catvod.crawler.JsLoader;
import com.p2p.P2PClass;

import me.jessyan.autosize.AutoSizeConfig;
import me.jessyan.autosize.unit.Subunits;

/**
 * @author pj567
 * @date :2020/12/17
 * @description:
 */
public class App extends MultiDexApplication {
    private static App instance;

    private static P2PClass p;
    public static String burl;
    private static String dashData;

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        initParams();
        DiagLog.start(this);
        // r74：旧版本可能落盘过本机 BitmapFactory 解不开的封面，启动时后台转码/清理一次。
        com.github.tvbox.osc.cache.CoverStore.healLegacyCovers(this);
        OkGoHelper.init(); //台标获取
        // EpgUtil 改为直播 EPG 查询时按需懒加载，避免冷启动主线程同步读取解析 108KB assets JSON。
        // 初始化Web服务器
        ControlManager.init(this);
        //初始化数据库
        AppDataManager.init();
        LoadSir.beginBuilder()
                .addCallback(new EmptyCallback())
                .addCallback(new LoadingCallback())
                .commit();
        AutoSizeConfig.getInstance().setCustomFragment(true).getUnitsManager()
                .setSupportDP(false)
                .setSupportSP(false)
                .setSupportSubunits(Subunits.MM);
        // r113：B01 为纯 EXO 引擎，冷启动跳过无用的 IJK .so / J4A 原生库加载；清理缓存异步执行。
        QuickJSLoader.init();
        Thread cleanCacheThread = new Thread(FileUtils::cleanPlayerCache, "clean-player-cache");
        cleanCacheThread.setDaemon(true);
        cleanCacheThread.start();
        registerForegroundCallbacks();
    }

    /** An Activity transition is not an app-background event. Count started pages, not resumed pages. */
    private void registerForegroundCallbacks() {
        // A new process may restore an interrupted session; explicit Back has already cleared active.
        com.github.tvbox.osc.cache.PlaybackSession.background(this);
        registerActivityLifecycleCallbacks(new Application.ActivityLifecycleCallbacks() {
            private int started;
            @Override public void onActivityStarted(Activity activity) {
                if (started++ == 0) com.github.tvbox.osc.diag.DiagLog.event("app_foreground");
            }
            @Override public void onActivityStopped(Activity activity) {
                started = Math.max(0, started - 1);
                if (started == 0 && !activity.isChangingConfigurations()) {
                    com.github.tvbox.osc.cache.PlaybackSession.background(activity);
                    com.github.tvbox.osc.diag.DiagLog.event("app_background");
                    // 切后台立刻补传一次：不依赖用户去点「立即上传」。
                    com.github.tvbox.osc.diag.DiagLog.uploadNow();
                }
            }
            @Override public void onActivityResumed(Activity activity) { }
            @Override public void onActivityPaused(Activity activity) { }
            @Override public void onActivityCreated(Activity activity, Bundle state) { }
            @Override public void onActivitySaveInstanceState(Activity activity, Bundle state) { }
            @Override public void onActivityDestroyed(Activity activity) {
                com.github.tvbox.osc.update.UpdateDialog.onActivityDestroyed(activity);
            }
        });
    }

    private void initParams() {
        // Hawk
        Hawk.init(this).build();
        Hawk.put(HawkConfig.DEBUG_OPEN, false);
        Hawk.put(HawkConfig.PLAYER_IS_LIVE, false);
        // r97：B01 只保留 EXO。IJk 没有 PCM 增益、>100% 音量还要切换引擎，直接写死不再给选择。
        Hawk.put(HawkConfig.PLAY_TYPE, 2);
        Hawk.put(HawkConfig.LIVE_PLAY_TYPE, 2);
    }

    public static App getInstance() {
        return instance;
    }

    @Override
    public void onTerminate() {
        super.onTerminate();
        JsLoader.destroy();
    }


    private VodInfo vodInfo;
    public void setVodInfo(VodInfo vodinfo){
        this.vodInfo = vodinfo;
    }
    public VodInfo getVodInfo(){
        return this.vodInfo;
    }

    public static P2PClass getp2p() {
        try {
            if (p == null) {
                p = new P2PClass(FileUtils.getExternalCachePath());
            }
            return p;
        } catch (Exception e) {
            LOG.e(e.toString());
            return null;
        }
    }

    public Activity getCurrentActivity() {
        return AppManager.getInstance().currentActivity();
    }

    public void setDashData(String data) {
        dashData = data;
    }
    public String getDashData() {
        return dashData;
    }
}