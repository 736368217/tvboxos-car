package com.github.tvbox.osc.util;

import android.content.res.AssetManager;

import com.github.tvbox.osc.base.App;
import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.lang.reflect.Type;
import java.util.HashMap;

public class EpgUtil {

    private static final Gson GSON = new Gson();
    private static volatile boolean loaded = false;
    private static volatile HashMap<String, JsonObject> epgHashMap = new HashMap<>();

    /** 懒加载：仅在进入直播 EPG 查询时才解析 108 KB epg_data.json，避免冷启动阻塞主线程。 */
    public static void init() {
        ensureLoaded();
    }

    private static void ensureLoaded() {
        if (loaded) return;
        synchronized (EpgUtil.class) {
            if (loaded) return;
            HashMap<String, JsonObject> map = new HashMap<>();
            boolean ok = false;
            try (InputStreamReader inputStreamReader = new InputStreamReader(
                    App.getInstance().getAssets().open("epg_data.json"), "UTF-8");
                 BufferedReader br = new BufferedReader(inputStreamReader)) {
                StringBuilder builder = new StringBuilder(112 * 1024);
                String line;
                while ((line = br.readLine()) != null) {
                    builder.append(line);
                }
                if (builder.length() > 0) {
                    JsonObject epgDoc = GSON.fromJson(builder.toString(), (Type) JsonObject.class);
                    if (epgDoc != null && epgDoc.has("epgs") && epgDoc.get("epgs").isJsonArray()) {
                        for (JsonElement opt : epgDoc.get("epgs").getAsJsonArray()) {
                            if (opt == null || !opt.isJsonObject()) continue;
                            JsonObject obj = opt.getAsJsonObject();
                            if (!obj.has("name") || obj.get("name").isJsonNull()) continue;
                            String name = obj.get("name").getAsString().trim();
                            for (String string : name.split(",")) {
                                if (!string.isEmpty()) {
                                    map.put(string, obj);
                                }
                            }
                        }
                    }
                }
                ok = true;
            } catch (Exception e) {
                e.printStackTrace();
            }
            if (ok) {
                epgHashMap = map;
                loaded = true;
            }
        }
    }

    public static String[] getEpgInfo(String channelName) {
        if (channelName == null || channelName.isEmpty()) return null;
        ensureLoaded();
        try {
            JsonObject obj = epgHashMap.get(channelName);
            if (obj != null) {
                return new String[] {
                        obj.get("logo").getAsString(),
                        obj.get("epgid").getAsString()
                };
            }
        } catch (Exception ex) {
            ex.printStackTrace();
        }
        return null;
    }
}
