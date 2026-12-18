package com.github.tvbox.osc.cache;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.Log;
import android.util.LruCache;
import android.widget.ImageView;

import com.bumptech.glide.Glide;
import com.github.tvbox.osc.util.CoverKey;
import com.github.tvbox.osc.util.DefaultConfig;
import com.github.tvbox.osc.util.ImgUtil;

import java.io.File;
import java.lang.ref.WeakReference;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 历史/收藏/首页「观看历史」封面的**唯一**绑定入口。
 *
 * <p>r68 之前这些页面各写一份 Glide 逻辑，问题是：网络请求失败时
 * {@code ImgUtil.getListener().onLoadFailed} 会无条件 {@code setImageDrawable(fallback)}，
 * 可能把 CoverStore 已经显示好的本地真图重新盖成随机色块；而首页观看历史压根没读
 * CoverStore。现在统一为：</p>
 *
 * <ol>
 *   <li>bind 前 {@code Glide.with(view).clear(view)}，让旧请求的失败回调不再落到新条目；</li>
 *   <li>本地缓存（内容键优先、URL 键次之）命中 → **直接 decodeFile + setImageBitmap**，
 *       彻底绕开 Glide / OkHttp / DNS，这是"一定显示"的路径；</li>
 *   <li>没命中才走 Glide 网络，同时发起 CoverStore 落盘；落盘成功用同样的 decodeFile
 *       立刻换成真图，并用 token 防止 RecyclerView 复用错位；</li>
 *   <li>网络失败只在该条目仍绑定同一张图时显示色块。</li>
 * </ol>
 */
public final class CoverBinder {

    public static final String TAG = "CoverCache";
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    /** 28 MiB 内存封面缓存：避免历史/收藏/首页返回时重复同步解码卡住主线程。 */
    private static final int MEM_CACHE_MAX_BYTES = 28 * 1024 * 1024;
    private static final LruCache<String, Bitmap> MEM_CACHE = new LruCache<String, Bitmap>(MEM_CACHE_MAX_BYTES) {
        @Override
        protected int sizeOf(String key, Bitmap value) {
            if (value == null) return 0;
            return Math.max(1, value.getAllocationByteCount());
        }
    };
    /** 轻量键映射（content/url 文件名或 token -> 本地路径），用于主线程零磁盘 IO 命中 MEM_CACHE。 */
    private static final LruCache<String, String> KEY_TO_PATH = new LruCache<>(512);
    private static final AtomicInteger DECODE_THREAD_SEQ = new AtomicInteger(1);
    private static final ExecutorService DECODE_POOL = Executors.newFixedThreadPool(2, runnable -> {
        Thread thread = new Thread(runnable, "cover-decode-" + DECODE_THREAD_SEQ.getAndIncrement());
        thread.setDaemon(true);
        return thread;
    });

    private CoverBinder() {
    }

    /** 清空内存封面缓存（供 CoverStore.clear() 调用）。 */
    public static void clearMemoryCache() {
        MEM_CACHE.evictAll();
        KEY_TO_PATH.evictAll();
    }

    /**
     * 修正订阅返回的坏封面地址。
     *
     * <p>「爱动漫」订阅的详情接口把 vod_pic 返回成相对路径，旧版 JS 统一补到 API 域名
     * m3u8.girigirilove.com，实测 404；真图在 jpg.girigirilove.com。列表页因为返回的是
     * 完整 jpg URL 所以一直有图，但写进历史的详情 pic 是坏地址 —— 这解释了「软件没变、
     * 另一客户端最近的历史也全没封面」。这里兼容已经写进数据库的旧记录，订阅侧同步修 JS。</p>
     */
    public static String repairUrl(String pic) {
        if (TextUtils.isEmpty(pic)) return "";
        String value = pic.trim();
        String clean = CoverKey.normalize(value);
        if (clean.matches("(?i)^https?://(?:m3u8\\.)?girigirilove\\.com/(?:upload/vod|vod)/.+$")) {
            String path = clean.replaceFirst("(?i)^https?://(?:m3u8\\.)?girigirilove\\.com/", "");
            String suffix = value.substring(clean.length());
            return "https://jpg.girigirilove.com/" + path + suffix;
        }
        return value;
    }

    /** 绑定到 item_grid 风格的卡片。width/height 为像素，<=0 时用 ImgUtil 默认值。 */
    public static void bind(ImageView view, String rawPic, String name, String sourceKey,
                            int widthPx, int heightPx) {
        if (view == null) return;
        final String token = CoverKey.normalize(rawPic == null ? "" : rawPic)
                + "\u0000" + (name == null ? "" : name) + "\u0000" + (sourceKey == null ? "" : sourceKey);
        view.setTag(com.github.tvbox.osc.R.id.ivThumb, token);
        try {
            Glide.with(view).clear(view);
        } catch (Throwable ignored) {
        }

        final String pic = repairUrl(DefaultConfig.checkReplaceProxy(
                rawPic == null ? "" : rawPic));
        final String contentKey = CoverKey.contentFileName(name, sourceKey);
        final String urlKey = CoverKey.fileName(pic);

        // 1. 纯内存快路径：主线程 0 磁盘 IO、0 锁、0 decodeFile。
        Bitmap cached = lookupMemoryBitmap(token, contentKey, urlKey);
        if (cached != null) {
            view.setScaleType(ImageView.ScaleType.CENTER_CROP);
            view.setImageBitmap(cached);
            return;
        }
        view.setImageDrawable(null);

        // 2. 磁盘查找与 BitmapFactory.decodeFile 全部下沉到有界 2 线程守护池。
        final Context appCtx = view.getContext().getApplicationContext();
        final WeakReference<ImageView> viewRef = new WeakReference<>(view);
        final int w = widthPx;
        final int h = heightPx;
        DECODE_POOL.execute(() -> {
            ImageView target = viewRef.get();
            if (target == null || !token.equals(target.getTag(com.github.tvbox.osc.R.id.ivThumb))) {
                return;
            }
            final String contentPath = CoverStore.findLocalPathByContent(appCtx, name, sourceKey);
            final String localPath = TextUtils.isEmpty(contentPath)
                    ? CoverStore.findLocalPath(appCtx, pic, name, sourceKey) : contentPath;

            if (!TextUtils.isEmpty(localPath)) {
                Bitmap decoded = decodeAndCache(localPath, token, contentKey, urlKey);
                if (decoded != null) {
                    Log.i(TAG, "cover: local bitmap hit name=" + name + " path=" + localPath);
                    if (!TextUtils.isEmpty(pic) && !TextUtils.isEmpty(contentPath)) {
                        CoverStore.reindex(appCtx, pic, contentPath);
                    }
                    postBitmap(viewRef, token, decoded);
                    return;
                }
            }

            // 本地未命中或坏文件已提交后台自愈 → 回到主线程走网络/色块兜底。
            MAIN.post(() -> {
                ImageView v = viewRef.get();
                if (v == null || !token.equals(v.getTag(com.github.tvbox.osc.R.id.ivThumb))) return;
                if (TextUtils.isEmpty(pic)) {
                    Log.i(TAG, "cover: empty pic and no local name=" + name);
                    v.setImageDrawable(ImgUtil.createTextDrawable(name));
                    return;
                }
                Log.i(TAG, "cover: network fallback name=" + name + " url="
                        + CoverKey.normalize(pic).substring(0, Math.min(96, CoverKey.normalize(pic).length())));
                ImgUtil.load(pic, v, 10, w, h, name);
                CoverStore.remember(appCtx, pic, name, sourceKey, () -> {
                    ImageView current = viewRef.get();
                    if (current == null || !token.equals(current.getTag(com.github.tvbox.osc.R.id.ivThumb))) return;
                    DECODE_POOL.execute(() -> {
                        ImageView still = viewRef.get();
                        if (still == null || !token.equals(still.getTag(com.github.tvbox.osc.R.id.ivThumb))) return;
                        String ready = CoverStore.findLocalPath(appCtx, pic, name, sourceKey);
                        if (TextUtils.isEmpty(ready)) return;
                        Bitmap resolved = decodeAndCache(ready, token, contentKey, urlKey);
                        if (resolved != null) {
                            Log.i(TAG, "cover: resolved from disk name=" + name);
                            postBitmap(viewRef, token, resolved);
                        }
                    });
                });
            });
        });
    }

    private static Bitmap lookupMemoryBitmap(String token, String contentKey, String urlKey) {
        String path = KEY_TO_PATH.get(token);
        if (path == null && contentKey != null) path = KEY_TO_PATH.get(contentKey);
        if (path == null && urlKey != null) path = KEY_TO_PATH.get(urlKey);
        if (path == null) return null;
        Bitmap bitmap = MEM_CACHE.get(path);
        if (bitmap != null && !bitmap.isRecycled()) {
            KEY_TO_PATH.put(token, path);
            return bitmap;
        }
        return null;
    }

    private static void postBitmap(WeakReference<ImageView> viewRef, String token, Bitmap bitmap) {
        MAIN.post(() -> {
            ImageView v = viewRef.get();
            if (v == null || !token.equals(v.getTag(com.github.tvbox.osc.R.id.ivThumb))) return;
            if (bitmap.isRecycled()) return;
            try {
                Glide.with(v).clear(v);
            } catch (Throwable ignored) {
            }
            v.setScaleType(ImageView.ScaleType.CENTER_CROP);
            v.setImageBitmap(bitmap);
        });
    }

    /** 后台线程解码本地文件并写入 LruCache；文件损坏时触发自愈并返回 null。 */
    private static Bitmap decodeAndCache(String path, String token, String contentKey, String urlKey) {
        Bitmap existing = MEM_CACHE.get(path);
        if (existing != null && !existing.isRecycled()) {
            rememberKeyMapping(path, token, contentKey, urlKey);
            return existing;
        }
        try {
            File file = new File(path);
            if (!file.isFile() || file.length() <= 0) return null;
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inPreferredConfig = Bitmap.Config.RGB_565;
            options.inSampleSize = sampleSize(file.length());
            Bitmap bitmap = BitmapFactory.decodeFile(path, options);
            if (bitmap == null) {
                Log.w(TAG, "cover: decode failed path=" + path);
                // r74：这个文件已经证明本机解不开，立即走后台转码/删除，
                // 避免同一坏文件每次绑定都失败、每次都重新走网络。
                CoverStore.healFile(file);
                return null;
            }
            MEM_CACHE.put(path, bitmap);
            rememberKeyMapping(path, token, contentKey, urlKey);
            return bitmap;
        } catch (Throwable error) {
            Log.w(TAG, "cover: local load error " + error);
            return null;
        }
    }

    private static void rememberKeyMapping(String path, String token, String contentKey, String urlKey) {
        if (token != null) KEY_TO_PATH.put(token, path);
        if (contentKey != null) KEY_TO_PATH.put(contentKey, path);
        if (urlKey != null) KEY_TO_PATH.put(urlKey, path);
    }

    private static int sampleSize(long bytes) {
        // 封面最大 2MB；>600KB 降采样，避免历史列表一次解几十张大图 OOM。
        if (bytes > 1_500_000L) return 4;
        if (bytes > 600_000L) return 2;
        return 1;
    }
}
