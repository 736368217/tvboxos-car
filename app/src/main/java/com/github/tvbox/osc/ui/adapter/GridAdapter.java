package com.github.tvbox.osc.ui.adapter;

import android.graphics.Bitmap;
import android.text.TextUtils;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.TextView;

import com.bumptech.glide.Glide;
import com.chad.library.adapter.base.BaseQuickAdapter;
import com.chad.library.adapter.base.BaseViewHolder;
import com.github.tvbox.osc.R;
import com.github.tvbox.osc.bean.Movie;
import com.github.tvbox.osc.util.ImgUtil;

import java.util.ArrayList;

import me.jessyan.autosize.utils.AutoSizeUtils;

public class GridAdapter extends BaseQuickAdapter<Movie.Video, BaseViewHolder> {
    private boolean mShowList;
    private int defaultWidth;
    public ImgUtil.Style style;

    public GridAdapter(boolean showList, ImgUtil.Style style) {
        super(showList ? R.layout.item_list : R.layout.item_grid, new ArrayList<>());
        this.mShowList = showList;
        if (style != null) {
            if ("list".equals(style.type)) this.mShowList = true;
            this.defaultWidth = ImgUtil.getStyleDefaultWidth(style);
        }
        this.style = style;
    }

    private void safeClearGlide(ImageView ivThumb) {
        try {
            Glide.with(ivThumb).clear(ivThumb);
        } catch (Throwable ignored) {
        }
    }

    @Override
    protected void convert(BaseViewHolder helper, Movie.Video item) {
        if (this.mShowList) {
            helper.setText(R.id.tvNote, item.note);
            helper.setText(R.id.tvName, item.name);
            ImageView ivThumb = helper.getView(R.id.ivThumb);
            String pic = item.pic == null ? "" : item.pic.trim();
            if (!TextUtils.isEmpty(pic)) {
                if (ImgUtil.isBase64Image(pic)) {
                    safeClearGlide(ivThumb);
                    Bitmap bmp = ImgUtil.decodeBase64ToBitmap(pic);
                    if (bmp != null) {
                        ivThumb.setImageBitmap(bmp);
                    } else {
                        ivThumb.setImageDrawable(ImgUtil.createTextDrawable(item.name));
                    }
                } else {
                    int roundingRadius = AutoSizeUtils.mm2px(mContext, 10);
                    int imageWidth = AutoSizeUtils.mm2px(mContext, 240);
                    int imageHeight = AutoSizeUtils.mm2px(mContext, 336);
                    if (style != null) {
                        ImgUtil.load(pic, ivThumb, roundingRadius, imageWidth, imageHeight, item.name, ImageView.ScaleType.CENTER_CROP);
                    } else {
                        ImgUtil.load(pic, ivThumb, roundingRadius, imageWidth, imageHeight, item.name);
                    }
                }
            } else {
                safeClearGlide(ivThumb);
                ivThumb.setImageDrawable(ImgUtil.createTextDrawable(item.name));
            }
            return;
        }

        TextView tvYear = helper.getView(R.id.tvYear);
        if (item.year <= 0) {
            tvYear.setVisibility(View.GONE);
        } else {
            tvYear.setText(String.valueOf(item.year));
            tvYear.setVisibility(View.VISIBLE);
        }
        TextView tvLang = helper.getView(R.id.tvLang);
        tvLang.setVisibility(View.GONE);
        TextView tvArea = helper.getView(R.id.tvArea);
        tvArea.setVisibility(View.GONE);
        TextView tvNote = helper.getView(R.id.tvNote);
        if (TextUtils.isEmpty(item.note)) {
            tvNote.setText("");
            tvNote.setVisibility(View.GONE);
        } else {
            tvNote.setText(item.note);
            tvNote.setVisibility(View.VISIBLE);
        }
        helper.setText(R.id.tvName, item.name);
        helper.setText(R.id.tvActor, item.actor);
        ImageView ivThumb = helper.getView(R.id.ivThumb);
        int newWidth = ImgUtil.defaultWidth;
        int newHeight = ImgUtil.defaultHeight;
        if (style != null && style.ratio > 0f && !Float.isNaN(style.ratio)) {
            newWidth = defaultWidth;
            newHeight = Math.max(1, (int) (newWidth / style.ratio));
        }
        String pic = item.pic == null ? "" : item.pic.trim();
        if (!TextUtils.isEmpty(pic)) {
            if (ImgUtil.isBase64Image(pic)) {
                safeClearGlide(ivThumb);
                Bitmap bmp = ImgUtil.decodeBase64ToBitmap(pic);
                if (bmp != null) {
                    ivThumb.setImageBitmap(bmp);
                } else {
                    ivThumb.setImageDrawable(ImgUtil.createTextDrawable(item.name));
                }
            } else {
                int roundingRadius = AutoSizeUtils.mm2px(mContext, 10);
                int imageWidth = AutoSizeUtils.mm2px(mContext, newWidth);
                int imageHeight = AutoSizeUtils.mm2px(mContext, newHeight);
                if (style != null) {
                    ImgUtil.load(pic, ivThumb, roundingRadius, imageWidth, imageHeight, item.name, ImageView.ScaleType.CENTER_CROP);
                } else {
                    ImgUtil.load(pic, ivThumb, roundingRadius, imageWidth, imageHeight, item.name);
                }
            }
        } else {
            safeClearGlide(ivThumb);
            ivThumb.setImageDrawable(ImgUtil.createTextDrawable(item.name));
        }
        applyStyleToImage(ivThumb);
    }

    private void applyStyleToImage(final ImageView ivThumb) {
        if (style != null && style.ratio > 0f && !Float.isNaN(style.ratio)) {
            ViewGroup container = (ViewGroup) ivThumb.getParent();
            int width = defaultWidth;
            int height = Math.max(1, (int) (width / style.ratio));
            ViewGroup.LayoutParams containerParams = container.getLayoutParams();
            containerParams.height = AutoSizeUtils.mm2px(mContext, height);
            containerParams.width = AutoSizeUtils.mm2px(mContext, width);
            container.setLayoutParams(containerParams);
        }
    }
}
