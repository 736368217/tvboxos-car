package com.github.tvbox.osc.ui.dialog;

import android.content.Context;
import android.view.View;
import android.widget.TextView;

import androidx.annotation.NonNull;

import com.github.tvbox.osc.R;

import org.jetbrains.annotations.NotNull;

public class DescDialog extends BaseDialog {

    public DescDialog(@NonNull @NotNull Context context) {
        super(context);
        setContentView(R.layout.dialog_desc);
        setCanceledOnTouchOutside(true);
        View close = findViewById(R.id.btnClose);
        if (close != null) {
            close.setOnClickListener(v -> dismiss());
        }
    }

    public void setDescribe(String describe) {
        TextView tvDescribe = findViewById(R.id.describe);
        if (tvDescribe != null) {
            tvDescribe.setText(describe);
            tvDescribe.requestFocus();
        }
    }
}
