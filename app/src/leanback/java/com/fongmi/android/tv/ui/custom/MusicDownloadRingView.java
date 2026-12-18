package com.fongmi.android.tv.ui.custom;

import android.animation.ObjectAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.util.AttributeSet;
import android.view.View;
import android.view.animation.LinearInterpolator;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

/**
 * 音乐下载进度环：套在播放页下载按钮外一圈，像电池电量环，
 * 只画环不显示任何文字/百分比字符。百分比由已下字节/总字节算出后传入；
 * 解析中或总大小未知时转圈（不确定进度），下载完成/失败由调用方隐藏。
 */
public class MusicDownloadRingView extends View {

    private static final int TRACK_COLOR = Color.parseColor("#D8E6F5");
    private static final int PROGRESS_COLOR = Color.parseColor("#0A84FF");

    private final Paint trackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint progressPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF arcBounds = new RectF();

    /** 0~100 为确定进度；-1 为不确定进度（解析中/总大小未知，转圈）。 */
    private int percent = -1;
    private ObjectAnimator spinner;

    public MusicDownloadRingView(@NonNull Context context) {
        super(context);
        init();
    }

    public MusicDownloadRingView(@NonNull Context context, @Nullable AttributeSet attrs) {
        super(context, attrs);
        init();
    }

    public MusicDownloadRingView(@NonNull Context context, @Nullable AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        init();
    }

    private void init() {
        float density = getResources().getDisplayMetrics().density;
        float stroke = Math.max(2f, 3f * density);
        trackPaint.setStyle(Paint.Style.STROKE);
        trackPaint.setStrokeWidth(stroke);
        trackPaint.setColor(TRACK_COLOR);
        progressPaint.setStyle(Paint.Style.STROKE);
        progressPaint.setStrokeWidth(stroke);
        progressPaint.setStrokeCap(Paint.Cap.ROUND);
        progressPaint.setColor(PROGRESS_COLOR);
        // 环只是指示层，绝不挡下载按钮的点击。
        setClickable(false);
        setFocusable(false);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
    }

    /** 显示进度环：percent 0~100 按百分比画弧，传 -1 转圈表示解析中/总大小未知。 */
    public void showProgress(int percent) {
        this.percent = percent < 0 ? -1 : Math.min(100, percent);
        setVisibility(VISIBLE);
        if (this.percent < 0) startSpinner();
        else stopSpinner();
        invalidate();
    }

    /** 隐藏进度环（下载完成/失败时调用），并停掉转圈动画。 */
    public void hide() {
        stopSpinner();
        percent = -1;
        setVisibility(GONE);
    }

    private void startSpinner() {
        if (spinner != null && spinner.isRunning()) return;
        if (spinner == null) {
            spinner = ObjectAnimator.ofFloat(this, View.ROTATION, 0f, 360f);
            spinner.setDuration(900);
            spinner.setInterpolator(new LinearInterpolator());
            spinner.setRepeatCount(ObjectAnimator.INFINITE);
        }
        spinner.start();
    }

    private void stopSpinner() {
        if (spinner != null) spinner.cancel();
        setRotation(0f);
    }

    @Override
    protected void onDetachedFromWindow() {
        stopSpinner();
        super.onDetachedFromWindow();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float stroke = progressPaint.getStrokeWidth();
        float inset = stroke / 2f + 1f;
        arcBounds.set(inset, inset, getWidth() - inset, getHeight() - inset);
        if (arcBounds.width() <= 0 || arcBounds.height() <= 0) return;
        // 底环整圈，进度弧从正上方顺时针走百分比。
        canvas.drawArc(arcBounds, 0f, 360f, false, trackPaint);
        float sweep = percent < 0 ? 100f : percent * 3.6f;
        if (sweep > 0f) canvas.drawArc(arcBounds, -90f, sweep, false, progressPaint);
    }
}
