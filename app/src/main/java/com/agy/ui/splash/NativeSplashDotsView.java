package com.agy.ui.splash;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.RectF;
import android.util.AttributeSet;
import android.view.View;
import android.view.animation.AccelerateDecelerateInterpolator;

/**
 * Clean, lightweight native splash loading view (zero WebView RAM overhead).
 * Displays a smooth pulsing tinted Antigravity logo with seamless entrance fade,
 * falling back to three subtle pulsing dots if the bitmap resource is absent.
 */
public class NativeSplashDotsView extends View {

    private final Paint logoPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Paint fallbackDotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF destRect = new RectF();
    private ValueAnimator pulseAnimator;
    private ValueAnimator entranceAnimator;

    private float density = 1.0f;
    private float logoSizePx;
    private Bitmap logoBitmap;
    private float entranceAlpha = 0f;
    private float pulseAlpha = 1f;
    private boolean isDark = true;
    private boolean released = false;
    private boolean windowVisible = true;

    public NativeSplashDotsView(Context context) {
        super(context);
        init();
    }

    public NativeSplashDotsView(Context context, AttributeSet attrs) {
        super(context, attrs);
        init();
    }

    public NativeSplashDotsView(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        init();
    }

    private void init() {
        density = getResources().getDisplayMetrics().density;
        logoSizePx = 56.0f * density;
        fallbackDotPaint.setStyle(Paint.Style.FILL);

        updateTint();

        try {
            int logoResId = getResources().getIdentifier(
                    "splash_logo", "drawable", getContext().getPackageName());
            if (logoResId != 0) {
                logoBitmap = BitmapFactory.decodeResource(getResources(), logoResId);
            }
        } catch (Throwable ignored) {
        }
    }

    public void setDotColor(int color) {
        // Adapt dark/light mode from theme color
        isDark = (color == android.graphics.Color.WHITE);
        updateTint();
        invalidate();
    }

    public void setDark(boolean dark) {
        isDark = dark;
        updateTint();
        invalidate();
    }

    private void updateTint() {
        // Material neutral gray: #9AA0A6 for dark mode, #5F6368 for light mode
        int gray = isDark ? 0xFF9AA0A6 : 0xFF5F6368;
        logoPaint.setColorFilter(new PorterDuffColorFilter(gray, PorterDuff.Mode.SRC_IN));
        fallbackDotPaint.setColor(gray);
    }

    public void startAnimation() {
        if (released) {
            return;
        }
        stopAnimation();

        // 1. Smooth entrance fade-in
        entranceAnimator = ValueAnimator.ofFloat(0f, 1f);
        entranceAnimator.setDuration(600);
        entranceAnimator.setInterpolator(new AccelerateDecelerateInterpolator());
        entranceAnimator.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override
            public void onAnimationUpdate(ValueAnimator animation) {
                entranceAlpha = ((Float) animation.getAnimatedValue()).floatValue();
                invalidate();
            }
        });

        // 2. Slow, gentle continuous breathing animation (2400ms per phase)
        pulseAnimator = ValueAnimator.ofFloat(0.25f, 0.90f);
        pulseAnimator.setDuration(2400);
        pulseAnimator.setRepeatCount(ValueAnimator.INFINITE);
        pulseAnimator.setRepeatMode(ValueAnimator.REVERSE);
        pulseAnimator.setInterpolator(new AccelerateDecelerateInterpolator());
        pulseAnimator.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override
            public void onAnimationUpdate(ValueAnimator animation) {
                pulseAlpha = ((Float) animation.getAnimatedValue()).floatValue();
                invalidate();
            }
        });

        entranceAnimator.start();
        pulseAnimator.start();
    }

    public void stopAnimation() {
        if (entranceAnimator != null) {
            entranceAnimator.cancel();
            entranceAnimator = null;
        }
        if (pulseAnimator != null) {
            pulseAnimator.cancel();
            pulseAnimator = null;
        }
    }

    /** Permanently stops animations and releases decoded bitmap memory on Activity destroy. */
    public void release() {
        released = true;
        stopAnimation();
        if (logoBitmap != null) {
            try {
                if (!logoBitmap.isRecycled()) {
                    logoBitmap.recycle();
                }
            } catch (Throwable ignored) {
            }
            logoBitmap = null;
        }
    }

    private void updateAnimationState() {
        if (!released && isAttachedToWindow() && windowVisible && isShown()) {
            if (pulseAnimator == null || !pulseAnimator.isRunning()) {
                startAnimation();
            }
        } else {
            stopAnimation();
        }
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        windowVisible = (getWindowVisibility() == VISIBLE);
        updateAnimationState();
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        stopAnimation();
    }

    @Override
    protected void onVisibilityChanged(View changedView, int visibility) {
        super.onVisibilityChanged(changedView, visibility);
        updateAnimationState();
    }

    @Override
    protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        windowVisible = (visibility == VISIBLE);
        updateAnimationState();
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        float totalWidth = logoSizePx + getPaddingLeft() + getPaddingRight();
        float totalHeight = logoSizePx + getPaddingTop() + getPaddingBottom();
        setMeasuredDimension(
                resolveSize((int) Math.ceil(totalWidth), widthMeasureSpec),
                resolveSize((int) Math.ceil(totalHeight), heightMeasureSpec)
        );
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float centerX = getWidth() / 2f;
        float centerY = getHeight() / 2f;
        float currentAlpha = Math.max(0f, Math.min(1f, entranceAlpha * pulseAlpha));
        int alphaByte = Math.round(255 * currentAlpha);

        if (logoBitmap != null && !logoBitmap.isRecycled()) {
            float logoLeft = centerX - (logoSizePx / 2f);
            float logoTop = centerY - (logoSizePx / 2f);
            destRect.set(logoLeft, logoTop, logoLeft + logoSizePx, logoTop + logoSizePx);
            logoPaint.setAlpha(alphaByte);
            canvas.drawBitmap(logoBitmap, null, destRect, logoPaint);
            return;
        }

        // Lightweight native fallback dots if splash_logo bitmap could not be decoded.
        float radius = 3.0f * density;
        float spacing = 10.0f * density;
        fallbackDotPaint.setAlpha(alphaByte);
        canvas.drawCircle(centerX - spacing, centerY, radius, fallbackDotPaint);
        canvas.drawCircle(centerX, centerY, radius, fallbackDotPaint);
        canvas.drawCircle(centerX + spacing, centerY, radius, fallbackDotPaint);
    }
}
