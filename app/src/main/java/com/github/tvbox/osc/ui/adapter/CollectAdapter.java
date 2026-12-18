package com.github.tvbox.osc.ui.adapter;

import android.text.TextUtils;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.TextView;

import com.chad.library.adapter.base.BaseQuickAdapter;
import com.chad.library.adapter.base.BaseViewHolder;
import com.github.tvbox.osc.R;
import com.github.tvbox.osc.api.ApiConfig;
import com.github.tvbox.osc.bean.SourceBean;
import com.github.tvbox.osc.cache.VodCollect;
import com.github.tvbox.osc.util.ImgUtil;

import java.util.ArrayList;

import me.jessyan.autosize.utils.AutoSizeUtils;

public class CollectAdapter extends BaseQuickAdapter<VodCollect, BaseViewHolder> {
    private boolean deleteMode = false;

    public CollectAdapter() {
        super(R.layout.item_grid, new ArrayList<>());
    }

    public boolean isDeleteMode() {
        return deleteMode;
    }

    public void setDeleteMode(boolean deleteMode) {
        if (this.deleteMode == deleteMode) return;
        this.deleteMode = deleteMode;
        notifyDataSetChanged();
    }

    @Override
    protected void convert(BaseViewHolder helper, VodCollect item) {
        FrameLayout tvDel = helper.getView(R.id.delFrameLayout);
        tvDel.setVisibility(deleteMode ? View.VISIBLE : View.GONE);

        helper.getView(R.id.tvLang).setVisibility(View.GONE);
        helper.getView(R.id.tvArea).setVisibility(View.GONE);
        helper.getView(R.id.tvNote).setVisibility(View.GONE);
        helper.setText(R.id.tvName, item.name);
        TextView tvYear = helper.getView(R.id.tvYear);
        SourceBean source = ApiConfig.get().getSource(item.sourceKey);
        String siteName = source != null ? source.getName() : "";
        if (TextUtils.isEmpty(siteName)) {
            tvYear.setText("");
            tvYear.setVisibility(View.GONE);
        } else {
            tvYear.setText(siteName);
            tvYear.setVisibility(View.VISIBLE);
        }

        ImageView ivThumb = helper.getView(R.id.ivThumb);
        int width = AutoSizeUtils.mm2px(mContext, ImgUtil.defaultWidth);
        int height = AutoSizeUtils.mm2px(mContext, ImgUtil.defaultHeight);
        com.github.tvbox.osc.cache.CoverBinder.bind(ivThumb, item.pic, item.name,
                item.sourceKey, width, height);
    }
}