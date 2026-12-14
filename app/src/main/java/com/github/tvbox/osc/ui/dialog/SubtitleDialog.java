package com.github.tvbox.osc.ui.dialog;

import android.app.Activity;
import android.content.Context;
import android.content.ContextWrapper;
import android.view.View;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;

import com.github.tvbox.osc.R;
import com.github.tvbox.osc.subtitle.widget.SimpleSubtitleView;
import com.github.tvbox.osc.util.FastClickCheckUtil;
import com.github.tvbox.osc.util.SubtitleHelper;

import org.jetbrains.annotations.NotNull;

import java.util.Locale;

public class SubtitleDialog extends BaseDialog {

    private static final int TEXT_SIZE_STEP = 4;
    private static final int TIME_DELAY_STEP_MS = 500;

    public TextView selectInternal;
    private TextView selectLocal;
    private TextView selectRemote;
    private TextView subtitleSizeMinus;
    private TextView subtitleSizeText;
    private TextView subtitleSizePlus;
    private TextView subtitleTimeMinus;
    private TextView subtitleTimeText;
    private TextView subtitleTimePlus;
    private TextView subtitleStyleOne;
    private TextView subtitleStyleTwo;
    private TextView subtitlePositionText;
    private TextView subtitleTimeHint;
    private TextView closeSubtitle;
    private boolean exoInternalSubtitle;
    private int currentTimeDelayMs;

    private SearchSubtitleListener mSearchSubtitleListener;
    private LocalFileChooserListener mLocalFileChooserListener;
    private SubtitleViewListener mSubtitleViewListener;

    public SubtitleDialog(@NonNull @NotNull Context context) {
        super(context);
        Activity owner = unwrapActivity(context);
        if (owner != null) {
            setOwnerActivity(owner);
        }
        setCanceledOnTouchOutside(true);
        setContentView(R.layout.dialog_subtitle);
        initView(context);
    }

    private static Activity unwrapActivity(Context context) {
        Context cur = context;
        while (cur instanceof ContextWrapper) {
            if (cur instanceof Activity) return (Activity) cur;
            cur = ((ContextWrapper) cur).getBaseContext();
        }
        return cur instanceof Activity ? (Activity) cur : null;
    }

    private void initView(Context context) {
        selectInternal = findViewById(R.id.selectInternal);
        selectLocal = findViewById(R.id.selectLocal);
        selectRemote = findViewById(R.id.selectRemote);
        subtitleSizeMinus = findViewById(R.id.subtitleSizeMinus);
        subtitleSizeText = findViewById(R.id.subtitleSizeText);
        subtitleSizePlus = findViewById(R.id.subtitleSizePlus);
        subtitleTimeMinus = findViewById(R.id.subtitleTimeMinus);
        subtitleTimeText = findViewById(R.id.subtitleTimeText);
        subtitleTimePlus = findViewById(R.id.subtitleTimePlus);
        subtitleStyleOne = findViewById(R.id.subtitleStyleOne);
        subtitleStyleTwo = findViewById(R.id.subtitleStyleTwo);
        subtitlePositionText = findViewById(R.id.subtitlePositionText);
        subtitleTimeHint = findViewById(R.id.subtitleTimeHint);
        closeSubtitle = findViewById(R.id.closeSubtitle);

        View btnDismiss = findViewById(R.id.btnSubtitleDismiss);
        if (btnDismiss != null) {
            btnDismiss.setOnClickListener(v -> dismiss());
        }

        selectLocal.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                FastClickCheckUtil.check(view);
                dismiss();
                if (mLocalFileChooserListener != null) {
                    mLocalFileChooserListener.openLocalFileChooserDialog();
                }
            }
        });

        selectRemote.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                FastClickCheckUtil.check(view);
                dismiss();
                if (mSearchSubtitleListener != null) {
                    mSearchSubtitleListener.openSearchSubtitleDialog();
                }
            }
        });

        int size = SubtitleHelper.getTextSize(getOwnerActivity());
        subtitleSizeText.setText(Integer.toString(size));

        subtitleSizeMinus.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                if (exoInternalSubtitle) {
                    int scale = Math.max(50, SubtitleHelper.getExoSubtitleScale() - 5);
                    subtitleSizeText.setText(scale + "%");
                    SubtitleHelper.setExoSubtitleScale(scale);
                    if (mSubtitleViewListener != null) {
                        mSubtitleViewListener.setSubtitleScale(scale);
                    }
                    return;
                }
                int curSize = SubtitleHelper.getTextSize(getOwnerActivity()) - TEXT_SIZE_STEP;
                curSize = SubtitleHelper.clampTextSize(curSize);
                subtitleSizeText.setText(Integer.toString(curSize));
                SubtitleHelper.setTextSize(curSize);
                if (mSubtitleViewListener != null) {
                    mSubtitleViewListener.setTextSize(curSize);
                }
            }
        });
        subtitleSizePlus.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                if (exoInternalSubtitle) {
                    int scale = Math.min(200, SubtitleHelper.getExoSubtitleScale() + 5);
                    subtitleSizeText.setText(scale + "%");
                    SubtitleHelper.setExoSubtitleScale(scale);
                    if (mSubtitleViewListener != null) {
                        mSubtitleViewListener.setSubtitleScale(scale);
                    }
                    return;
                }
                int curSize = SubtitleHelper.getTextSize(getOwnerActivity()) + TEXT_SIZE_STEP;
                curSize = SubtitleHelper.clampTextSize(curSize);
                subtitleSizeText.setText(Integer.toString(curSize));
                SubtitleHelper.setTextSize(curSize);
                if (mSubtitleViewListener != null) {
                    mSubtitleViewListener.setTextSize(curSize);
                }
            }
        });

        currentTimeDelayMs = SubtitleHelper.getTimeDelay();
        subtitleTimeText.setText(formatDelaySeconds(currentTimeDelayMs));

        subtitleTimeMinus.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                FastClickCheckUtil.check(view);
                adjustTimeDelay(-TIME_DELAY_STEP_MS);
            }
        });
        subtitleTimePlus.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                FastClickCheckUtil.check(view);
                adjustTimeDelay(TIME_DELAY_STEP_MS);
            }
        });
        selectInternal.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                FastClickCheckUtil.check(view);
                dismiss();
                if (mSubtitleViewListener != null) {
                    mSubtitleViewListener.selectInternalSubtitle();
                }
            }
        });

        subtitleStyleOne.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                if (exoInternalSubtitle) {
                    float position = Math.min(80.0f, SubtitleHelper.getExoSubtitlePosition() + 0.5f);
                    SubtitleHelper.setExoSubtitlePosition(position);
                    subtitlePositionText.setText(position == 0.0f ? "0" : position + "%");
                    if (mSubtitleViewListener != null) {
                        mSubtitleViewListener.moveSubtitle(position);
                    }
                    return;
                }
                int style = 0;
                dismiss();
                if (mSubtitleViewListener != null) {
                    mSubtitleViewListener.setTextStyle(style);
                }
                Toast.makeText(getContext(), "设置样式成功", Toast.LENGTH_SHORT).show();
            }
        });

        subtitleStyleTwo.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                if (exoInternalSubtitle) {
                    float position = Math.max(-80.0f, SubtitleHelper.getExoSubtitlePosition() - 0.5f);
                    SubtitleHelper.setExoSubtitlePosition(position);
                    subtitlePositionText.setText(position == 0.0f ? "0" : position + "%");
                    if (mSubtitleViewListener != null) {
                        mSubtitleViewListener.moveSubtitle(position);
                    }
                    return;
                }
                int style = 1;
                dismiss();
                if (mSubtitleViewListener != null) {
                    mSubtitleViewListener.setTextStyle(style);
                }
                Toast.makeText(getContext(), "设置样式成功", Toast.LENGTH_SHORT).show();
            }
        });

        if (closeSubtitle != null) {
            closeSubtitle.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View view) {
                    FastClickCheckUtil.check(view);
                    if (mSubtitleViewListener != null) {
                        mSubtitleViewListener.closeSubtitle();
                    }
                    hideActiveSubtitleViews();
                    Toast.makeText(getContext(), "字幕已关闭", Toast.LENGTH_SHORT).show();
                    dismiss();
                }
            });
        }
    }

    private void adjustTimeDelay(int deltaMs) {
        currentTimeDelayMs += deltaMs;
        subtitleTimeText.setText(formatDelaySeconds(currentTimeDelayMs));
        SubtitleHelper.setTimeDelay(currentTimeDelayMs);
        if (mSubtitleViewListener != null) {
            mSubtitleViewListener.setSubtitleDelay(deltaMs);
        }
    }

    private static String formatDelaySeconds(int delayMs) {
        if (delayMs == 0) {
            return "0";
        }
        double seconds = delayMs / 1000.0;
        if (delayMs % 1000 == 0) {
            return String.format(Locale.US, "%d", delayMs / 1000);
        }
        return String.format(Locale.US, "%.1f", seconds);
    }

    private void hideActiveSubtitleViews() {
        Activity owner = getOwnerActivity();
        if (owner == null) {
            owner = unwrapActivity(getContext());
        }
        if (owner == null) {
            return;
        }
        View subView = owner.findViewById(R.id.subtitle_view);
        if (subView != null) {
            subView.setVisibility(View.GONE);
            if (subView instanceof SimpleSubtitleView) {
                SimpleSubtitleView simple = (SimpleSubtitleView) subView;
                simple.destroy();
                simple.clearSubtitleCache();
                simple.isInternal = false;
            }
        }
        View lyricView = owner.findViewById(R.id.lyric_view);
        if (lyricView != null) {
            lyricView.setVisibility(View.GONE);
            if (lyricView instanceof SimpleSubtitleView) {
                SimpleSubtitleView simple = (SimpleSubtitleView) lyricView;
                simple.destroy();
                simple.clearSubtitleCache();
            }
        }
        View exoSubView = owner.findViewById(R.id.exo_subtitle_view);
        if (exoSubView != null) {
            exoSubView.setVisibility(View.GONE);
        }
    }

    public void setExoInternalSubtitle(boolean exoInternalSubtitle) {
        this.exoInternalSubtitle = exoInternalSubtitle;
        if (exoInternalSubtitle) {
            subtitleSizeText.setText(SubtitleHelper.getExoSubtitleScale() + "%");
            subtitleStyleOne.setText("字幕上移");
            subtitleStyleTwo.setText("字幕下移");
            subtitleStyleTwo.setTextColor(getContext().getResources().getColor(R.color.dialog_text_primary));
            float position = SubtitleHelper.getExoSubtitlePosition();
            subtitlePositionText.setText(position == 0.0f ? "0" : position + "%");
            subtitleTimeHint.setText("字幕延时对内置字幕有效");
        } else {
            subtitleSizeText.setText(Integer.toString(SubtitleHelper.getTextSize(getOwnerActivity())));
            subtitleStyleOne.setText("字幕样式一");
            subtitleStyleTwo.setText("字幕样式二");
            subtitleStyleTwo.setTextColor(getContext().getResources().getColor(R.color.color_FFB6C1));
            subtitlePositionText.setText("");
            subtitleTimeHint.setText("字幕延时仅对外挂字幕有效");
        }
    }

    public void setLocalFileChooserListener(LocalFileChooserListener localFileChooserListener) {
        mLocalFileChooserListener = localFileChooserListener;
    }

    public interface LocalFileChooserListener {
        void openLocalFileChooserDialog();
    }

    public void setSearchSubtitleListener(SearchSubtitleListener searchSubtitleListener) {
        mSearchSubtitleListener = searchSubtitleListener;
    }

    public interface SearchSubtitleListener {
        void openSearchSubtitleDialog();
    }

    public void setSubtitleViewListener(SubtitleViewListener subtitleViewListener) {
        mSubtitleViewListener = subtitleViewListener;
    }

    public interface SubtitleViewListener {
        void setTextSize(int size);
        void setSubtitleDelay(int milliseconds);
        void selectInternalSubtitle();
        void setTextStyle(int style);
        void setSubtitleScale(int scale);
        void moveSubtitle(float offset);
        default void closeSubtitle() {}
    }
}
