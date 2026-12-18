package com.github.tvbox.osc.ui.adapter;

import android.widget.TextView;

import androidx.core.content.ContextCompat;
import androidx.recyclerview.widget.RecyclerView;

import com.chad.library.adapter.base.BaseQuickAdapter;
import com.chad.library.adapter.base.BaseViewHolder;
import com.github.tvbox.osc.R;

import java.util.ArrayList;
import java.util.List;

public class GridFilterKVAdapter extends BaseQuickAdapter<String, BaseViewHolder> {
    private final List<String> optionKeys = new ArrayList<>();
    private String selectedKey = null;

    public GridFilterKVAdapter() {
        super(R.layout.item_grid_filter_value, new ArrayList<>());
    }

    public void setOptions(List<String> labels, List<String> keys, String selectedKey) {
        optionKeys.clear();
        if (keys != null) {
            optionKeys.addAll(keys);
        }
        this.selectedKey = selectedKey;
        setNewData(labels != null ? new ArrayList<>(labels) : new ArrayList<>());
    }

    public void setSelectedKey(String selectedKey) {
        this.selectedKey = selectedKey;
        notifyDataSetChanged();
    }

    public String getSelectedKey() {
        return selectedKey;
    }

    public String getKeyAt(int position) {
        if (position < 0 || position >= optionKeys.size()) {
            return null;
        }
        return optionKeys.get(position);
    }

    @Override
    protected void convert(BaseViewHolder helper, String item) {
        int pos = helper.getAdapterPosition();
        if (pos == RecyclerView.NO_POSITION) {
            pos = helper.getLayoutPosition();
        }
        if (pos == RecyclerView.NO_POSITION) {
            pos = getData().indexOf(item);
        }
        String itemKey = getKeyAt(pos);
        boolean isSelected = selectedKey != null && selectedKey.equals(itemKey);
        TextView valueTv = helper.getView(R.id.filterValue);
        valueTv.setText(item);
        valueTv.setSelected(isSelected);
        valueTv.getPaint().setFakeBoldText(isSelected);
        valueTv.setTextColor(ContextCompat.getColor(mContext, R.color.color_FFFFFF));
    }
}