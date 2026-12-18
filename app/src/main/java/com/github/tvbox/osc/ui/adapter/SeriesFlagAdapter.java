package com.github.tvbox.osc.ui.adapter;

import android.app.Activity;
import android.content.Context;
import android.content.ContextWrapper;
import android.graphics.Color;
import android.graphics.Typeface;
import android.view.View;
import android.widget.TextView;

import com.chad.library.adapter.base.BaseQuickAdapter;
import com.chad.library.adapter.base.BaseViewHolder;
import com.github.tvbox.osc.R;
import com.github.tvbox.osc.bean.VodInfo;

import java.util.ArrayList;

/**
 * @author pj567
 * @date :2020/12/22
 * @description:
 */
public class SeriesFlagAdapter extends BaseQuickAdapter<VodInfo.VodSeriesFlag, BaseViewHolder> {
    public SeriesFlagAdapter() {
        super(R.layout.item_series_flag, new ArrayList<>());
    }

    private static Activity findActivity(Context context) {
        while (context instanceof ContextWrapper) {
            if (context instanceof Activity) {
                return (Activity) context;
            }
            context = ((ContextWrapper) context).getBaseContext();
        }
        return null;
    }

    @Override
    protected void convert(BaseViewHolder helper, VodInfo.VodSeriesFlag item) {
        TextView tvSeries = helper.getView(R.id.tvSeriesFlag);
        View select = helper.getView(R.id.tvSeriesFlagSelect);
        helper.itemView.setSelected(item.selected);
        select.setVisibility(item.selected ? View.VISIBLE : View.GONE);
        tvSeries.setTextColor(Color.WHITE);
        tvSeries.setTypeface(null, item.selected ? Typeface.BOLD : Typeface.NORMAL);
        helper.setText(R.id.tvSeriesFlag, item.name);
        Activity activity = findActivity(helper.itemView.getContext());
        View mSeriesGroupTv = activity != null ? activity.findViewById(R.id.mSeriesGroupTv) : null;
        View mGridViewQuality = activity != null ? activity.findViewById(R.id.mGridViewQuality) : null;
        if (mSeriesGroupTv != null && mSeriesGroupTv.getVisibility() == View.VISIBLE) {
            helper.itemView.setNextFocusDownId(R.id.mSeriesSortTv);
        } else if (mGridViewQuality != null && mGridViewQuality.getVisibility() == View.VISIBLE) {
            helper.itemView.setNextFocusDownId(R.id.mGridViewQuality);
        }else {
            helper.itemView.setNextFocusDownId(R.id.mGridView);
        }
        if (helper.getLayoutPosition() == getData().size() - 1) {
            helper.itemView.setId(View.generateViewId());
            helper.itemView.setNextFocusRightId(helper.itemView.getId());
        }else {
            helper.itemView.setNextFocusRightId(View.NO_ID);
        }
    }
}