package com.github.tvbox.osc.ui.adapter;

import android.view.View;
import android.widget.TextView;

import androidx.recyclerview.widget.RecyclerView;

import com.chad.library.adapter.base.BaseQuickAdapter;
import com.chad.library.adapter.base.BaseViewHolder;
import com.github.tvbox.osc.R;
import com.github.tvbox.osc.bean.MovieSort;

import java.util.ArrayList;

/**
 * @author pj567
 * @date :2020/12/21
 * @description:
 */
public class SortAdapter extends BaseQuickAdapter<MovieSort.SortData, BaseViewHolder> {
    private int selectedPosition = 0;

    public SortAdapter() {
        super(R.layout.item_home_sort, new ArrayList<>());
    }

    public int getSelectedPosition() {
        return selectedPosition;
    }

    public void setSelectedPosition(int position) {
        if (position < 0) position = 0;
        int prev = this.selectedPosition;
        this.selectedPosition = position;
        if (prev == position) {
            if (position < getItemCount()) {
                notifyItemChanged(position);
            }
            return;
        }
        if (prev >= 0 && prev < getItemCount()) {
            notifyItemChanged(prev);
        }
        if (position < getItemCount()) {
            notifyItemChanged(position);
        }
    }

    public void resetSelection() {
        selectedPosition = 0;
    }

    @Override
    protected void convert(BaseViewHolder helper, MovieSort.SortData item) {
        int pos = helper.getAdapterPosition();
        if (pos == RecyclerView.NO_POSITION) {
            pos = getData().indexOf(item);
        }
        boolean isSelected = pos == selectedPosition;
        helper.itemView.setSelected(isSelected);
        TextView tvTitle = helper.getView(R.id.tvTitle);
        tvTitle.setText(item.name);
        tvTitle.getPaint().setFakeBoldText(isSelected);
        tvTitle.setTextColor(mContext.getResources().getColor(
                isSelected ? R.color.color_FFFFFF : R.color.color_BBFFFFFF));
        tvTitle.invalidate();

        boolean hasFilters = isSelected && item.filters != null && !item.filters.isEmpty();
        boolean hasActiveFilter = hasFilters && item.filterSelectCount() > 0;
        helper.getView(R.id.tvFilterColor).setVisibility(hasActiveFilter ? View.VISIBLE : View.GONE);
        helper.getView(R.id.tvFilter).setVisibility(hasFilters && !hasActiveFilter ? View.VISIBLE : View.GONE);
    }
}