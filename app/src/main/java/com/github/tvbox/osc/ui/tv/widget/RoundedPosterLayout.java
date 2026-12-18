package com.github.tvbox.osc.ui.tv.widget;

import android.content.Context;
import android.graphics.Outline;
import android.util.AttributeSet;
import android.view.View;
import android.view.ViewOutlineProvider;
import android.widget.FrameLayout;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import me.jessyan.autosize.utils.AutoSizeUtils;

/**
 * Hardware-clipped rounded container for poster cards (Browse/Category, Home, Search, History, Detail).
 *
 * <p>Clips BOTH {@code ivThumb} (regardless of whether the bitmap came from Glide RGB_565, local
 * CoverBinder decodeFile, base64, or fallback drawable) AND {@code thumbScrim} to the exact same
 * concentric corner radius (9mm inside the 10mm outer focus frame with 1mm padding), eliminating
 * square-poster vs rounded-scrim corner mismatch across every card surface.</p>
 */
public class RoundedPosterLayout extends FrameLayout {

    private float radiusPx;

    public RoundedPosterLayout(@NonNull Context context) {
        super(context);
        init(context);
    }

    public RoundedPosterLayout(@NonNull Context context, @Nullable AttributeSet attrs) {
        super(context, attrs);
        init(context);
    }

    public RoundedPosterLayout(@NonNull Context context, @Nullable AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        init(context);
    }

    private void init(Context context) {
        radiusPx = AutoSizeUtils.mm2px(context, 9.0f);
        setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, Outline outline) {
                int w = view.getWidth();
                int h = view.getHeight();
                if (w > 0 && h > 0) {
                    float r = Math.min(radiusPx, Math.min(w, h) * 0.5f);
                    outline.setRoundRect(0, 0, w, h, r);
                }
            }
        });
        setClipToOutline(true);
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        radiusPx = AutoSizeUtils.mm2px(getContext(), 9.0f);
        invalidateOutline();
    }
}
