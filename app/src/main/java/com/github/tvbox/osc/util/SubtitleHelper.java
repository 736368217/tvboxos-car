package com.github.tvbox.osc.util;

import android.app.Activity;

import com.orhanobut.hawk.Hawk;

public class SubtitleHelper {

    public static final int DEFAULT_TEXT_SIZE = 64;
    public static final int MIN_TEXT_SIZE = 36;
    public static final int MAX_TEXT_SIZE = 110;

    public static int getSubtitleTextAutoSize(Activity activity) {
        return DEFAULT_TEXT_SIZE;
    }

    public static int getTextSize(Activity activity) {
        int autoSize = getSubtitleTextAutoSize(activity);
        int subtitleConfigSize = Hawk.get(HawkConfig.SUBTITLE_TEXT_SIZE, autoSize);
        return clampTextSize(subtitleConfigSize);
    }

    public static void setTextSize(int size) {
        Hawk.put(HawkConfig.SUBTITLE_TEXT_SIZE, clampTextSize(size));
    }

    public static int clampTextSize(int size) {
        return Math.max(MIN_TEXT_SIZE, Math.min(MAX_TEXT_SIZE, size));
    }

    public static int getTimeDelay() {
        return Hawk.get(HawkConfig.SUBTITLE_TIME_DELAY, 0);
    }

    public static void setTimeDelay(int delay) {
        Hawk.put(HawkConfig.SUBTITLE_TIME_DELAY, delay);
    }

    public static int getExoSubtitleScale() {
        return Hawk.get(HawkConfig.SUBTITLE_EXO_SCALE, 100);
    }

    public static void setExoSubtitleScale(int scale) {
        Hawk.put(HawkConfig.SUBTITLE_EXO_SCALE, scale);
    }

    public static float getExoSubtitlePosition() {
        return Hawk.get(HawkConfig.SUBTITLE_EXO_POSITION, 0.0f);
    }

    public static void setExoSubtitlePosition(float position) {
        Hawk.put(HawkConfig.SUBTITLE_EXO_POSITION, position);
    }

}
