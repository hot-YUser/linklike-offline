package com.linklike.offline;

import android.animation.ValueAnimator;
import android.app.Dialog;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.animation.DecelerateInterpolator;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Zero-dependency Material Design 3 (Dynamic Color + Expressive grouped lists) primitives
 * using stock Android Framework APIs only.
 */
public final class M3Ui {
    private M3Ui() {}

    public static final class Colors {
        public final int surfaceBg;
        public final int surfaceCard;
        public final int surfaceNav;
        public final int surfaceDialog;
        public final int primary;
        public final int onPrimary;
        public final int primaryContainer;
        public final int onPrimaryContainer;
        public final int secondaryContainer;
        public final int onSecondaryContainer;
        public final int onSurface;
        public final int onSurfaceVariant;
        public final int outline;
        public final int outlineVariant;
        public final int error;
        public final int errorContainer;
        public final int onErrorContainer;
        public final int inverseSurface;
        public final int inverseOnSurface;
        public final int ripple;

        // Heatmap status roles (green -> amber -> orange -> red)
        public final int okFg = 0xFF1E7E34;
        public final int okBg = 0xFFE6F4EA;
        public final int warnFg = 0xFFA86400;
        public final int warnBg = 0xFFFEF7E0;
        public final int orangeFg = 0xFFC85000;
        public final int orangeBg = 0xFFFEEFE3;

        private Colors(int surfaceBg, int surfaceCard, int surfaceNav, int surfaceDialog,
                       int primary, int onPrimary, int primaryContainer, int onPrimaryContainer,
                       int secondaryContainer, int onSecondaryContainer,
                       int onSurface, int onSurfaceVariant, int outline, int outlineVariant,
                       int error, int errorContainer, int onErrorContainer) {
            this.surfaceBg = surfaceBg;
            this.surfaceCard = surfaceCard;
            this.surfaceNav = surfaceNav;
            this.surfaceDialog = surfaceDialog;
            this.primary = primary;
            this.onPrimary = onPrimary;
            this.primaryContainer = primaryContainer;
            this.onPrimaryContainer = onPrimaryContainer;
            this.secondaryContainer = secondaryContainer;
            this.onSecondaryContainer = onSecondaryContainer;
            this.onSurface = onSurface;
            this.onSurfaceVariant = onSurfaceVariant;
            this.outline = outline;
            this.outlineVariant = outlineVariant;
            this.error = error;
            this.errorContainer = errorContainer;
            this.onErrorContainer = onErrorContainer;
            this.inverseSurface = 0xFF2E3135;
            this.inverseOnSurface = 0xFFF2F0F4;
            this.ripple = withAlpha(onSurface, 0x1F);
        }

        public static Colors from(Context ctx) {
            if (Build.VERSION.SDK_INT >= 34) {
                try {
                    return new Colors(
                        ctx.getColor(android.R.color.system_surface_container_low_light),
                        ctx.getColor(android.R.color.system_surface_container_lowest_light),
                        ctx.getColor(android.R.color.system_surface_container_light),
                        ctx.getColor(android.R.color.system_surface_container_high_light),
                        ctx.getColor(android.R.color.system_primary_light),
                        ctx.getColor(android.R.color.system_on_primary_light),
                        ctx.getColor(android.R.color.system_primary_container_light),
                        ctx.getColor(android.R.color.system_on_primary_container_light),
                        ctx.getColor(android.R.color.system_secondary_container_light),
                        ctx.getColor(android.R.color.system_on_secondary_container_light),
                        ctx.getColor(android.R.color.system_on_surface_light),
                        ctx.getColor(android.R.color.system_on_surface_variant_light),
                        ctx.getColor(android.R.color.system_outline_light),
                        ctx.getColor(android.R.color.system_outline_variant_light),
                        ctx.getColor(android.R.color.system_error_light),
                        ctx.getColor(android.R.color.system_error_container_light),
                        ctx.getColor(android.R.color.system_on_error_container_light)
                    );
                } catch (Throwable ignored) {}
            }
            if (Build.VERSION.SDK_INT >= 31) {
                try {
                    return new Colors(
                        ctx.getColor(android.R.color.system_neutral1_50),
                        ctx.getColor(android.R.color.system_neutral1_0),
                        ctx.getColor(android.R.color.system_neutral1_100),
                        ctx.getColor(android.R.color.system_neutral1_100),
                        ctx.getColor(android.R.color.system_accent1_600),
                        ctx.getColor(android.R.color.system_neutral1_0),
                        ctx.getColor(android.R.color.system_accent1_100),
                        ctx.getColor(android.R.color.system_accent1_900),
                        ctx.getColor(android.R.color.system_accent2_100),
                        ctx.getColor(android.R.color.system_accent2_900),
                        ctx.getColor(android.R.color.system_neutral1_900),
                        ctx.getColor(android.R.color.system_neutral2_700),
                        ctx.getColor(android.R.color.system_neutral2_500),
                        ctx.getColor(android.R.color.system_neutral2_200),
                        0xFFB3261E, 0xFFF9DEDC, 0xFF410E0B
                    );
                } catch (Throwable ignored) {}
            }
            return new Colors(
                0xFFF6F8FC, 0xFFFFFFFF, 0xFFEEF2F8, 0xFFE9EEF6,
                0xFF355CA8, 0xFFFFFFFF, 0xFFD9E2F6, 0xFF102042,
                0xFFDCE3F2, 0xFF141C2B,
                0xFF1A1C1E, 0xFF45474E, 0xFF75777F, 0xFFC5C6D0,
                0xFFB3261E, 0xFFF9DEDC, 0xFF410E0B
            );
        }
    }

    public enum IconKind {
        BACK, HOME, ASSETS, GAME, SYSTEM, CHEVRON_RIGHT, EXPAND_MORE, EXPAND_LESS, CHECK, DOWNLOAD, DELETE, SEARCH
    }

    public enum ButtonStyle {
        FILLED, TONAL, OUTLINED, TEXT, DANGER_TONAL
    }

    public interface OnToggleListener {
        void onToggle(boolean checked);
    }

    public interface OnPickListener {
        void onPick(String value, String label);
    }

    public interface OnEditSaveListener {
        void onSave(String[] values);
    }

    public interface OnSeriesPickListener {
        void onPick(int seriesId);
    }

    public static int dp(Context ctx, int dp) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, dp, ctx.getResources().getDisplayMetrics()));
    }

    public static int withAlpha(int color, int alpha) {
        return (color & 0x00FFFFFF) | ((alpha & 0xFF) << 24);
    }

    public static int blendColor(int a, int b, float t) {
        float u = Math.max(0f, Math.min(1f, t));
        int ar = (a >> 16) & 0xFF, ag = (a >> 8) & 0xFF, ab = a & 0xFF, aa = (a >> 24) & 0xFF;
        int br = (b >> 16) & 0xFF, bg = (b >> 8) & 0xFF, bb = b & 0xFF, ba = (b >> 24) & 0xFF;
        int r = Math.round(ar + (br - ar) * u);
        int g = Math.round(ag + (bg - ag) * u);
        int bl = Math.round(ab + (bb - ab) * u);
        int al = Math.round(aa + (ba - aa) * u);
        return Color.argb(al, r, g, bl);
    }

    public static Drawable roundedRect(int fillColor, int radiusPx) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(fillColor);
        gd.setCornerRadius(radiusPx);
        return gd;
    }

    public static Drawable roundedRect(int fillColor, int strokeColor, int strokePx, int radiusPx) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(fillColor);
        if (strokePx > 0) gd.setStroke(strokePx, strokeColor);
        gd.setCornerRadius(radiusPx);
        return gd;
    }

    public static Drawable rippleBackground(int bgColor, int rippleColor, int topRadiusPx, int bottomRadiusPx, int strokeColor, int strokePx) {
        float[] radii = {
            topRadiusPx, topRadiusPx, topRadiusPx, topRadiusPx,
            bottomRadiusPx, bottomRadiusPx, bottomRadiusPx, bottomRadiusPx
        };
        GradientDrawable content = new GradientDrawable();
        content.setColor(bgColor);
        content.setCornerRadii(radii);
        if (strokePx > 0) content.setStroke(strokePx, strokeColor);

        GradientDrawable mask = new GradientDrawable();
        mask.setColor(Color.WHITE);
        mask.setCornerRadii(radii);

        return new RippleDrawable(ColorStateList.valueOf(rippleColor), content, mask);
    }

    public static Drawable circleRipple(int rippleColor) {
        GradientDrawable mask = new GradientDrawable();
        mask.setShape(GradientDrawable.OVAL);
        mask.setColor(Color.WHITE);
        return new RippleDrawable(ColorStateList.valueOf(rippleColor), null, mask);
    }

    public static final class IconDrawable extends Drawable {
        private final IconKind kind;
        private final int sizePx;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

        public IconDrawable(Context ctx, IconKind kind, int color, int sizeDp) {
            this.kind = kind;
            this.sizePx = dp(ctx, sizeDp);
            paint.setColor(color);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
            paint.setStrokeWidth(Math.max(2f, dp(ctx, 2) * 0.9f));
        }

        public void setTintColor(int color) {
            paint.setColor(color);
            invalidateSelf();
        }

        @Override
        public int getIntrinsicWidth() { return sizePx; }

        @Override
        public int getIntrinsicHeight() { return sizePx; }

        @Override
        public void draw(Canvas c) {
            float w = getBounds().width();
            float h = getBounds().height();
            float ox = getBounds().left;
            float oy = getBounds().top;
            float s = Math.min(w, h) / 24f;
            float sw = Math.max(1.8f, 1.9f * s);
            paint.setStrokeWidth(sw);
            c.save();
            c.translate(ox + (w - 24f * s) * 0.5f, oy + (h - 24f * s) * 0.5f);
            Path p = new Path();
            switch (kind) {
                case BACK:
                    p.moveTo(19 * s, 12 * s);
                    p.lineTo(5 * s, 12 * s);
                    p.moveTo(11.5f * s, 5.5f * s);
                    p.lineTo(5 * s, 12 * s);
                    p.lineTo(11.5f * s, 18.5f * s);
                    c.drawPath(p, paint);
                    break;
                case HOME:
                    p.moveTo(3.5f * s, 10.5f * s);
                    p.lineTo(12 * s, 3.8f * s);
                    p.lineTo(20.5f * s, 10.5f * s);
                    p.moveTo(5.5f * s, 9.5f * s);
                    p.lineTo(5.5f * s, 19.5f * s);
                    p.lineTo(9.8f * s, 19.5f * s);
                    p.lineTo(9.8f * s, 14.2f * s);
                    p.lineTo(14.2f * s, 14.2f * s);
                    p.lineTo(14.2f * s, 19.5f * s);
                    p.lineTo(18.5f * s, 19.5f * s);
                    p.lineTo(18.5f * s, 9.5f * s);
                    c.drawPath(p, paint);
                    break;
                case ASSETS:
                    p.moveTo(12 * s, 3.2f * s);
                    p.lineTo(20.5f * s, 7.6f * s);
                    p.lineTo(12 * s, 12 * s);
                    p.lineTo(3.5f * s, 7.6f * s);
                    p.close();
                    p.moveTo(3.5f * s, 12.2f * s);
                    p.lineTo(12 * s, 16.6f * s);
                    p.lineTo(20.5f * s, 12.2f * s);
                    p.moveTo(3.5f * s, 16.6f * s);
                    p.lineTo(12 * s, 21f * s);
                    p.lineTo(20.5f * s, 16.6f * s);
                    c.drawPath(p, paint);
                    break;
                case GAME:
                    RectF pad = new RectF(3 * s, 6.2f * s, 21 * s, 17.8f * s);
                    c.drawRoundRect(pad, 5 * s, 5 * s, paint);
                    p.moveTo(8.5f * s, 9.8f * s);
                    p.lineTo(8.5f * s, 14.2f * s);
                    p.moveTo(6.3f * s, 12 * s);
                    p.lineTo(10.7f * s, 12 * s);
                    c.drawPath(p, paint);
                    paint.setStyle(Paint.Style.FILL);
                    c.drawCircle(15.2f * s, 13.2f * s, 1.15f * s, paint);
                    c.drawCircle(17.4f * s, 10.8f * s, 1.15f * s, paint);
                    paint.setStyle(Paint.Style.STROKE);
                    break;
                case SYSTEM:
                    // Clean 3-track sliders
                    p.moveTo(4 * s, 6.5f * s);
                    p.lineTo(11 * s, 6.5f * s);
                    p.moveTo(15 * s, 6.5f * s);
                    p.lineTo(20 * s, 6.5f * s);
                    p.moveTo(4 * s, 12 * s);
                    p.lineTo(7 * s, 12 * s);
                    p.moveTo(11 * s, 12 * s);
                    p.lineTo(20 * s, 12 * s);
                    p.moveTo(4 * s, 17.5f * s);
                    p.lineTo(13 * s, 17.5f * s);
                    p.moveTo(17 * s, 17.5f * s);
                    p.lineTo(20 * s, 17.5f * s);
                    c.drawPath(p, paint);
                    c.drawCircle(13 * s, 6.5f * s, 2 * s, paint);
                    c.drawCircle(9 * s, 12 * s, 2 * s, paint);
                    c.drawCircle(15 * s, 17.5f * s, 2 * s, paint);
                    break;
                case CHEVRON_RIGHT:
                    p.moveTo(9.5f * s, 6.5f * s);
                    p.lineTo(15 * s, 12 * s);
                    p.lineTo(9.5f * s, 17.5f * s);
                    c.drawPath(p, paint);
                    break;
                case EXPAND_MORE:
                    p.moveTo(6.5f * s, 9.5f * s);
                    p.lineTo(12 * s, 15 * s);
                    p.lineTo(17.5f * s, 9.5f * s);
                    c.drawPath(p, paint);
                    break;
                case EXPAND_LESS:
                    p.moveTo(6.5f * s, 14.5f * s);
                    p.lineTo(12 * s, 9 * s);
                    p.lineTo(17.5f * s, 14.5f * s);
                    c.drawPath(p, paint);
                    break;
                case CHECK:
                    p.moveTo(5.5f * s, 12.5f * s);
                    p.lineTo(10 * s, 17 * s);
                    p.lineTo(18.5f * s, 7.5f * s);
                    c.drawPath(p, paint);
                    break;
                case DOWNLOAD:
                    p.moveTo(12 * s, 4.5f * s);
                    p.lineTo(12 * s, 14.5f * s);
                    p.moveTo(8 * s, 10.8f * s);
                    p.lineTo(12 * s, 14.8f * s);
                    p.lineTo(16 * s, 10.8f * s);
                    p.moveTo(5.5f * s, 19 * s);
                    p.lineTo(18.5f * s, 19 * s);
                    c.drawPath(p, paint);
                    break;
                case DELETE:
                    p.moveTo(6 * s, 7 * s);
                    p.lineTo(18 * s, 7 * s);
                    p.moveTo(9.5f * s, 7 * s);
                    p.lineTo(10.2f * s, 4.8f * s);
                    p.lineTo(13.8f * s, 4.8f * s);
                    p.lineTo(14.5f * s, 7 * s);
                    p.moveTo(7.5f * s, 7 * s);
                    p.lineTo(8.3f * s, 19 * s);
                    p.lineTo(15.7f * s, 19 * s);
                    p.lineTo(16.5f * s, 7 * s);
                    c.drawPath(p, paint);
                    break;
                case SEARCH:
                    c.drawCircle(10.5f * s, 10.5f * s, 5.8f * s, paint);
                    p.moveTo(15 * s, 15 * s);
                    p.lineTo(19.5f * s, 19.5f * s);
                    c.drawPath(p, paint);
                    break;
            }
            c.restore();
        }

        @Override public void setAlpha(int alpha) { paint.setAlpha(alpha); }
        @Override public void setColorFilter(ColorFilter cf) { paint.setColorFilter(cf); }
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }

    /** Authentic 52x32dp Material 3 animated pill switch. */
    public static final class M3Switch extends View {
        private final Colors c;
        private final Paint trackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint thumbPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint checkPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF trackRect = new RectF();
        private final Path checkPath = new Path();
        private boolean checked;
        private float progress;
        private ValueAnimator anim;

        public M3Switch(Context ctx, Colors c, boolean initial) {
            super(ctx);
            this.c = c;
            this.checked = initial;
            this.progress = initial ? 1f : 0f;
            strokePaint.setStyle(Paint.Style.STROKE);
            checkPaint.setStyle(Paint.Style.STROKE);
            checkPaint.setStrokeCap(Paint.Cap.ROUND);
            checkPaint.setStrokeJoin(Paint.Join.ROUND);
        }

        public boolean isChecked() { return checked; }

        public void setChecked(boolean value, boolean animate) {
            if (checked == value) return;
            checked = value;
            if (anim != null) anim.cancel();
            if (!animate) {
                progress = checked ? 1f : 0f;
                invalidate();
                return;
            }
            anim = ValueAnimator.ofFloat(progress, checked ? 1f : 0f);
            anim.setDuration(160);
            anim.setInterpolator(new DecelerateInterpolator());
            anim.addUpdateListener(a -> {
                progress = (float) a.getAnimatedValue();
                invalidate();
            });
            anim.start();
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            setMeasuredDimension(dp(getContext(), 52), dp(getContext(), 32));
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float w = getWidth();
            float h = getHeight();
            float border = dp(getContext(), 2);
            trackRect.set(border * 0.5f, border * 0.5f, w - border * 0.5f, h - border * 0.5f);
            float rad = h * 0.5f;

            trackPaint.setColor(blendColor(c.surfaceNav, c.primary, progress));
            canvas.drawRoundRect(trackRect, rad, rad, trackPaint);

            if (progress < 0.98f) {
                strokePaint.setStrokeWidth(border);
                strokePaint.setColor(withAlpha(c.outline, Math.round(255 * (1f - progress))));
                canvas.drawRoundRect(trackRect, rad, rad, strokePaint);
            }

            float thumbR = dp(getContext(), 8) + dp(getContext(), 4) * progress; // 16dp -> 24dp
            float cxStart = h * 0.5f;
            float cxEnd = w - h * 0.5f;
            float cx = cxStart + (cxEnd - cxStart) * progress;
            float cy = h * 0.5f;

            thumbPaint.setColor(blendColor(c.outline, c.onPrimary, progress));
            canvas.drawCircle(cx, cy, thumbR, thumbPaint);

            if (progress > 0.55f) {
                float a = (progress - 0.55f) / 0.45f;
                checkPaint.setColor(withAlpha(c.primary, Math.round(255 * a)));
                checkPaint.setStrokeWidth(Math.max(2f, dp(getContext(), 2) * 0.85f));
                float u = thumbR * 0.48f;
                checkPath.reset();
                checkPath.moveTo(cx - u * 0.85f, cy + u * 0.05f);
                checkPath.lineTo(cx - u * 0.15f, cy + u * 0.72f);
                checkPath.lineTo(cx + u * 0.9f, cy - u * 0.55f);
                canvas.drawPath(checkPath, checkPaint);
            }
        }
    }

    /** 4dp M3 rounded linear progress bar. */
    public static final class M3ProgressBar extends View {
        private final Paint trackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF trackRect = new RectF();
        private final RectF fillRect = new RectF();
        private float pct = 0f;

        public M3ProgressBar(Context ctx, Colors c) {
            super(ctx);
            trackPaint.setColor(c.secondaryContainer);
            fillPaint.setColor(c.primary);
        }

        public void setColor(int fgColor) {
            fillPaint.setColor(fgColor);
            invalidate();
        }

        public void setProgress(float percent) {
            this.pct = Math.max(0f, Math.min(100f, percent));
            invalidate();
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            int w = MeasureSpec.getSize(widthMeasureSpec);
            setMeasuredDimension(w, dp(getContext(), 4));
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float w = getWidth();
            float h = getHeight();
            float r = h * 0.5f;
            trackRect.set(0f, 0f, w, h);
            canvas.drawRoundRect(trackRect, r, r, trackPaint);
            if (pct > 0.1f) {
                float fw = Math.max(h, w * (pct / 100f));
                fillRect.set(0f, 0f, Math.min(w, fw), h);
                canvas.drawRoundRect(fillRect, r, r, fillPaint);
            }
        }
    }

    public static TextView sectionHeader(Context ctx, Colors c, String title, int topMarginDp) {
        TextView tv = new TextView(ctx);
        tv.setText(title);
        tv.setTextColor(c.primary);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        tv.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
        lp.setMargins(dp(ctx, 4), dp(ctx, topMarginDp), dp(ctx, 4), dp(ctx, 8));
        tv.setLayoutParams(lp);
        return tv;
    }

    public static View switchRow(Context ctx, Colors c, String title, String subtitle, boolean checked, OnToggleListener listener) {
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(ctx, 16), dp(ctx, 14), dp(ctx, 16), dp(ctx, 14));
        row.setMinimumHeight(dp(ctx, 56));

        LinearLayout texts = new LinearLayout(ctx);
        texts.setOrientation(LinearLayout.VERTICAL);

        TextView t = new TextView(ctx);
        t.setText(title);
        t.setTextColor(c.onSurface);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        texts.addView(t);

        if (subtitle != null && !subtitle.isEmpty()) {
            TextView sub = new TextView(ctx);
            sub.setText(subtitle);
            sub.setTextColor(c.onSurfaceVariant);
            sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            sub.setPadding(0, dp(ctx, 2), 0, 0);
            texts.addView(sub);
        }

        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tlp.setMargins(0, 0, dp(ctx, 12), 0);
        row.addView(texts, tlp);

        M3Switch sw = new M3Switch(ctx, c, checked);
        row.addView(sw);

        row.setClickable(true);
        row.setFocusable(true);
        row.setOnClickListener(v -> {
            boolean next = !sw.isChecked();
            sw.setChecked(next, true);
            if (listener != null) listener.onToggle(next);
        });
        return row;
    }

    public static View preferenceRow(Context ctx, Colors c, String title, String value, boolean showChevron, View.OnClickListener onClick) {
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(ctx, 16), dp(ctx, 14), dp(ctx, 16), dp(ctx, 14));
        row.setMinimumHeight(dp(ctx, 56));

        LinearLayout texts = new LinearLayout(ctx);
        texts.setOrientation(LinearLayout.VERTICAL);

        TextView t = new TextView(ctx);
        t.setText(title);
        t.setTextColor(c.onSurface);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        texts.addView(t);

        if (value != null && !value.isEmpty()) {
            TextView v = new TextView(ctx);
            v.setText(value);
            v.setTextColor(c.onSurfaceVariant);
            v.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            v.setMaxLines(2);
            v.setEllipsize(TextUtils.TruncateAt.END);
            v.setPadding(0, dp(ctx, 2), 0, 0);
            texts.addView(v);
        }

        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        row.addView(texts, tlp);

        if (showChevron) {
            ImageView chev = new ImageView(ctx);
            chev.setImageDrawable(new IconDrawable(ctx, IconKind.CHEVRON_RIGHT, c.onSurfaceVariant, 20));
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(dp(ctx, 20), dp(ctx, 20));
            clp.setMargins(dp(ctx, 8), 0, 0, 0);
            row.addView(chev, clp);
        }

        if (onClick != null) {
            row.setClickable(true);
            row.setFocusable(true);
            row.setOnClickListener(onClick);
        }
        return row;
    }

    /** Groups rows with M3 Expressive corners (20dp outer, 4dp inner, 2dp gap). */
    public static LinearLayout buildGroup(Context ctx, Colors c, List<View> rows) {
        LinearLayout group = new LinearLayout(ctx);
        group.setOrientation(LinearLayout.VERTICAL);
        int outerR = dp(ctx, 20);
        int innerR = dp(ctx, 4);
        int gap = dp(ctx, 2);
        int n = rows.size();
        for (int i = 0; i < n; i++) {
            View r = rows.get(i);
            int topR = (i == 0) ? outerR : innerR;
            int botR = (i == n - 1) ? outerR : innerR;
            r.setBackground(rippleBackground(c.surfaceCard, c.ripple, topR, botR, 0, 0));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            );
            if (i + 1 < n) lp.setMargins(0, 0, 0, gap);
            group.addView(r, lp);
        }
        return group;
    }

    public static TextView pillButton(Context ctx, Colors c, String text, ButtonStyle style, View.OnClickListener onClick) {
        TextView btn = new TextView(ctx);
        btn.setText(text);
        btn.setGravity(Gravity.CENTER);
        btn.setSingleLine(true);
        btn.setEllipsize(TextUtils.TruncateAt.END);
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        btn.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        btn.setMinimumHeight(dp(ctx, 40));
        btn.setPadding(dp(ctx, 18), dp(ctx, 9), dp(ctx, 18), dp(ctx, 9));

        int bg = 0, fg = c.primary, stroke = 0, strokeW = 0;
        switch (style) {
            case FILLED:
                bg = c.primary;
                fg = c.onPrimary;
                break;
            case TONAL:
                bg = c.secondaryContainer;
                fg = c.onSecondaryContainer;
                break;
            case OUTLINED:
                bg = Color.TRANSPARENT;
                fg = c.primary;
                stroke = c.outlineVariant;
                strokeW = Math.max(1, dp(ctx, 1));
                break;
            case TEXT:
                bg = Color.TRANSPARENT;
                fg = c.primary;
                break;
            case DANGER_TONAL:
                bg = c.errorContainer;
                fg = c.onErrorContainer;
                break;
        }
        btn.setTextColor(fg);
        int pillR = dp(ctx, 999);
        btn.setBackground(rippleBackground(bg, withAlpha(fg, 0x24), pillR, pillR, stroke, strokeW));
        btn.setClickable(true);
        btn.setFocusable(true);
        if (onClick != null) btn.setOnClickListener(onClick);
        return btn;
    }

    public static TextView statusPill(Context ctx, String text, int bgColor, int fgColor) {
        TextView tv = new TextView(ctx);
        tv.setText(text);
        tv.setTextColor(fgColor);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        tv.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        tv.setPadding(dp(ctx, 10), dp(ctx, 4), dp(ctx, 10), dp(ctx, 4));
        tv.setBackground(roundedRect(bgColor, dp(ctx, 999)));
        tv.setSingleLine(true);
        return tv;
    }

    public static Dialog createDialog(Context ctx, Colors c, View content) {
        Dialog dlg = new Dialog(ctx);
        dlg.requestWindowFeature(Window.FEATURE_NO_TITLE);
        FrameLayout frame = new FrameLayout(ctx);
        frame.setPadding(dp(ctx, 20), dp(ctx, 20), dp(ctx, 20), dp(ctx, 20));
        content.setBackground(roundedRect(c.surfaceDialog, dp(ctx, 28)));
        int maxW = Math.min(ctx.getResources().getDisplayMetrics().widthPixels - dp(ctx, 40), dp(ctx, 420));
        frame.addView(content, new FrameLayout.LayoutParams(maxW, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER));
        dlg.setContentView(frame);
        Window w = dlg.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            w.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        return dlg;
    }

    public static void showRadioDialog(Context ctx, Colors c, String title,
                                       String[] labels, String[] values, String currentValue,
                                       String cancelLabel, OnPickListener listener) {
        LinearLayout box = new LinearLayout(ctx);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(0, dp(ctx, 20), 0, dp(ctx, 14));

        TextView tvTitle = new TextView(ctx);
        tvTitle.setText(title);
        tvTitle.setTextColor(c.onSurface);
        tvTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
        tvTitle.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        tvTitle.setPadding(dp(ctx, 24), 0, dp(ctx, 24), dp(ctx, 12));
        box.addView(tvTitle);

        ScrollView sv = new ScrollView(ctx);
        LinearLayout list = new LinearLayout(ctx);
        list.setOrientation(LinearLayout.VERTICAL);
        sv.addView(list);

        int maxListH = Math.round(ctx.getResources().getDisplayMetrics().heightPixels * 0.55f);
        LinearLayout.LayoutParams svLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        svLp.weight = 1f;
        box.addView(sv, svLp);

        Dialog dlg = createDialog(ctx, c, box);

        for (int i = 0; i < labels.length; i++) {
            final int idx = i;
            boolean sel = values[i] != null && values[i].equalsIgnoreCase(currentValue);
            LinearLayout row = new LinearLayout(ctx);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(ctx, 24), dp(ctx, 12), dp(ctx, 24), dp(ctx, 12));
            row.setBackground(rippleBackground(Color.TRANSPARENT, c.ripple, 0, 0, 0, 0));

            RadioDot dot = new RadioDot(ctx, c, sel);
            LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(dp(ctx, 20), dp(ctx, 20));
            dlp.setMargins(0, 0, dp(ctx, 16), 0);
            row.addView(dot, dlp);

            TextView lbl = new TextView(ctx);
            lbl.setText(labels[i]);
            lbl.setTextColor(c.onSurface);
            lbl.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
            row.addView(lbl, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            row.setOnClickListener(v -> {
                dlg.dismiss();
                if (listener != null) listener.onPick(values[idx], labels[idx]);
            });
            list.addView(row);
        }

        if (labels.length * dp(ctx, 48) > maxListH) {
            svLp.height = maxListH;
        }

        LinearLayout actions = new LinearLayout(ctx);
        actions.setGravity(Gravity.END);
        actions.setPadding(dp(ctx, 16), dp(ctx, 8), dp(ctx, 16), 0);
        actions.addView(pillButton(ctx, c, cancelLabel, ButtonStyle.TEXT, v -> dlg.dismiss()));
        box.addView(actions);
        dlg.show();
    }

    public static void showConfirmDialog(Context ctx, Colors c, String title, String message,
                                         String confirmLabel, String cancelLabel, boolean destructive,
                                         Runnable onConfirm) {
        LinearLayout box = new LinearLayout(ctx);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(ctx, 24), dp(ctx, 22), dp(ctx, 24), dp(ctx, 18));

        TextView tvTitle = new TextView(ctx);
        tvTitle.setText(title);
        tvTitle.setTextColor(c.onSurface);
        tvTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
        tvTitle.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        box.addView(tvTitle);

        if (message != null && !message.isEmpty()) {
            TextView tvMsg = new TextView(ctx);
            tvMsg.setText(message);
            tvMsg.setTextColor(c.onSurfaceVariant);
            tvMsg.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            tvMsg.setPadding(0, dp(ctx, 12), 0, 0);
            box.addView(tvMsg);
        }

        Dialog dlg = createDialog(ctx, c, box);

        LinearLayout actions = new LinearLayout(ctx);
        actions.setGravity(Gravity.END);
        actions.setPadding(0, dp(ctx, 18), 0, 0);
        TextView btnCancel = pillButton(ctx, c, cancelLabel, ButtonStyle.TEXT, v -> dlg.dismiss());
        TextView btnOk = pillButton(ctx, c, confirmLabel,
            destructive ? ButtonStyle.DANGER_TONAL : ButtonStyle.FILLED, v -> {
                dlg.dismiss();
                if (onConfirm != null) onConfirm.run();
            });
        LinearLayout.LayoutParams okLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
        okLp.setMargins(dp(ctx, 8), 0, 0, 0);
        actions.addView(btnCancel);
        actions.addView(btnOk, okLp);
        box.addView(actions);
        dlg.show();
    }

    public static void showEditFieldsDialog(Context ctx, Colors c, String title,
                                            String[] fieldLabels, String[] fieldValues, boolean[] multiline,
                                            String saveLabel, String cancelLabel, OnEditSaveListener listener) {
        LinearLayout box = new LinearLayout(ctx);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(ctx, 24), dp(ctx, 22), dp(ctx, 24), dp(ctx, 18));

        TextView tvTitle = new TextView(ctx);
        tvTitle.setText(title);
        tvTitle.setTextColor(c.onSurface);
        tvTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
        tvTitle.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        tvTitle.setPadding(0, 0, 0, dp(ctx, 8));
        box.addView(tvTitle);

        ScrollView sv = new ScrollView(ctx);
        LinearLayout form = new LinearLayout(ctx);
        form.setOrientation(LinearLayout.VERTICAL);
        sv.addView(form);
        LinearLayout.LayoutParams svLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        svLp.weight = 1f;
        box.addView(sv, svLp);

        final EditText[] edits = new EditText[fieldLabels.length];
        for (int i = 0; i < fieldLabels.length; i++) {
            TextView fl = new TextView(ctx);
            fl.setText(fieldLabels[i]);
            fl.setTextColor(c.onSurfaceVariant);
            fl.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            fl.setPadding(dp(ctx, 2), dp(ctx, 10), 0, dp(ctx, 4));
            form.addView(fl);

            EditText et = new EditText(ctx);
            et.setText(fieldValues[i] != null ? fieldValues[i] : "");
            et.setTextColor(c.onSurface);
            et.setHintTextColor(c.outline);
            et.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            et.setPadding(dp(ctx, 12), dp(ctx, 10), dp(ctx, 12), dp(ctx, 10));
            et.setBackground(roundedRect(c.surfaceCard, c.outlineVariant, Math.max(1, dp(ctx, 1)), dp(ctx, 12)));
            if (multiline != null && i < multiline.length && multiline[i]) {
                et.setSingleLine(false);
                et.setMinLines(2);
                et.setMaxLines(4);
            } else {
                et.setSingleLine(true);
            }
            edits[i] = et;
            form.addView(et);
        }

        Dialog dlg = createDialog(ctx, c, box);

        LinearLayout actions = new LinearLayout(ctx);
        actions.setGravity(Gravity.END);
        actions.setPadding(0, dp(ctx, 16), 0, 0);
        TextView btnCancel = pillButton(ctx, c, cancelLabel, ButtonStyle.TEXT, v -> dlg.dismiss());
        TextView btnSave = pillButton(ctx, c, saveLabel, ButtonStyle.FILLED, v -> {
            String[] out = new String[edits.length];
            for (int i = 0; i < edits.length; i++) {
                out[i] = edits[i].getText() != null ? edits[i].getText().toString() : "";
            }
            dlg.dismiss();
            if (listener != null) listener.onSave(out);
        });
        LinearLayout.LayoutParams saveLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
        saveLp.setMargins(dp(ctx, 8), 0, 0, 0);
        actions.addView(btnCancel);
        actions.addView(btnSave, saveLp);
        box.addView(actions);
        dlg.show();
    }

    public static void showSearchablePickerDialog(Context ctx, Colors c, String title,
                                                  String searchHint, String noneLabel,
                                                  final int[] ids, final String[] labels,
                                                  final int selectedId, String cancelLabel,
                                                  final OnSeriesPickListener listener) {
        LinearLayout box = new LinearLayout(ctx);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(0, dp(ctx, 20), 0, dp(ctx, 14));

        TextView tvTitle = new TextView(ctx);
        tvTitle.setText(title);
        tvTitle.setTextColor(c.onSurface);
        tvTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
        tvTitle.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        tvTitle.setPadding(dp(ctx, 24), 0, dp(ctx, 24), dp(ctx, 10));
        box.addView(tvTitle);

        EditText search = new EditText(ctx);
        search.setHint(searchHint);
        search.setTextColor(c.onSurface);
        search.setHintTextColor(c.outline);
        search.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        search.setSingleLine(true);
        search.setPadding(dp(ctx, 14), dp(ctx, 10), dp(ctx, 14), dp(ctx, 10));
        search.setBackground(roundedRect(c.surfaceCard, c.outlineVariant, Math.max(1, dp(ctx, 1)), dp(ctx, 999)));
        LinearLayout.LayoutParams sLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sLp.setMargins(dp(ctx, 20), 0, dp(ctx, 20), dp(ctx, 8));
        box.addView(search, sLp);

        final List<Integer> filteredIdx = new ArrayList<>();
        filteredIdx.add(-1); // none option
        for (int i = 0; i < ids.length; i++) filteredIdx.add(i);

        ListView lv = new ListView(ctx);
        lv.setDivider(null);
        lv.setDividerHeight(0);
        int listH = Math.round(ctx.getResources().getDisplayMetrics().heightPixels * 0.48f);
        box.addView(lv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, listH));

        Dialog dlg = createDialog(ctx, c, box);

        BaseAdapter adapter = new BaseAdapter() {
            @Override public int getCount() { return filteredIdx.size(); }
            @Override public Object getItem(int pos) { return filteredIdx.get(pos); }
            @Override public long getItemId(int pos) { return pos; }

            @Override
            public View getView(int pos, View convertView, ViewGroup parent) {
                int idx = filteredIdx.get(pos);
                int rowId = (idx < 0) ? 0 : ids[idx];
                String rowLabel = (idx < 0) ? noneLabel : labels[idx];
                boolean sel = (rowId == selectedId);

                LinearLayout row = new LinearLayout(ctx);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding(dp(ctx, 24), dp(ctx, 11), dp(ctx, 24), dp(ctx, 11));
                row.setBackground(rippleBackground(Color.TRANSPARENT, c.ripple, 0, 0, 0, 0));

                RadioDot dot = new RadioDot(ctx, c, sel);
                LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(dp(ctx, 18), dp(ctx, 18));
                dlp.setMargins(0, 0, dp(ctx, 14), 0);
                row.addView(dot, dlp);

                TextView tv = new TextView(ctx);
                tv.setText(rowLabel);
                tv.setTextColor(c.onSurface);
                tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
                row.addView(tv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                return row;
            }
        };
        lv.setAdapter(adapter);
        lv.setOnItemClickListener((p, v, pos, id) -> {
            int idx = filteredIdx.get(pos);
            int pickedId = (idx < 0) ? 0 : ids[idx];
            dlg.dismiss();
            if (listener != null) listener.onPick(pickedId);
        });

        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) {
                String q = s == null ? "" : s.toString().trim().toLowerCase(Locale.US);
                filteredIdx.clear();
                if (q.isEmpty()) filteredIdx.add(-1);
                for (int i = 0; i < ids.length; i++) {
                    if (q.isEmpty() || labels[i].toLowerCase(Locale.US).contains(q)) {
                        filteredIdx.add(i);
                    }
                }
                adapter.notifyDataSetChanged();
            }
        });

        LinearLayout actions = new LinearLayout(ctx);
        actions.setGravity(Gravity.END);
        actions.setPadding(dp(ctx, 16), dp(ctx, 8), dp(ctx, 16), 0);
        actions.addView(pillButton(ctx, c, cancelLabel, ButtonStyle.TEXT, v -> dlg.dismiss()));
        box.addView(actions);
        dlg.show();
    }

    public static void showLogViewerDialog(Context ctx, Colors c, String title, String logs, String closeLabel) {
        LinearLayout box = new LinearLayout(ctx);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(ctx, 20), dp(ctx, 20), dp(ctx, 20), dp(ctx, 14));

        TextView tvTitle = new TextView(ctx);
        tvTitle.setText(title);
        tvTitle.setTextColor(c.onSurface);
        tvTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        tvTitle.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        tvTitle.setPadding(dp(ctx, 4), 0, dp(ctx, 4), dp(ctx, 10));
        box.addView(tvTitle);

        ScrollView sv = new ScrollView(ctx);
        HorizontalScrollView hsv = new HorizontalScrollView(ctx);
        TextView tvLogs = new TextView(ctx);
        tvLogs.setText(logs);
        tvLogs.setTextColor(c.onSurface);
        tvLogs.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        tvLogs.setTypeface(Typeface.MONOSPACE);
        tvLogs.setPadding(dp(ctx, 12), dp(ctx, 12), dp(ctx, 12), dp(ctx, 12));
        tvLogs.setTextIsSelectable(true);
        hsv.addView(tvLogs);
        sv.addView(hsv);
        sv.setBackground(roundedRect(c.surfaceCard, dp(ctx, 14)));
        int logH = Math.round(ctx.getResources().getDisplayMetrics().heightPixels * 0.50f);
        box.addView(sv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, logH));

        Dialog dlg = createDialog(ctx, c, box);
        LinearLayout actions = new LinearLayout(ctx);
        actions.setGravity(Gravity.END);
        actions.setPadding(0, dp(ctx, 10), 0, 0);
        actions.addView(pillButton(ctx, c, closeLabel, ButtonStyle.TEXT, v -> dlg.dismiss()));
        box.addView(actions);
        dlg.show();
    }

    private static final class RadioDot extends View {
        private final Colors c;
        private final boolean selected;
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);

        RadioDot(Context ctx, Colors c, boolean selected) {
            super(ctx);
            this.c = c;
            this.selected = selected;
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float cx = getWidth() * 0.5f;
            float cy = getHeight() * 0.5f;
            float r = Math.min(cx, cy) - dp(getContext(), 2);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(Math.max(2f, dp(getContext(), 2)));
            p.setColor(selected ? c.primary : c.outline);
            canvas.drawCircle(cx, cy, r, p);
            if (selected) {
                p.setStyle(Paint.Style.FILL);
                canvas.drawCircle(cx, cy, r * 0.52f, p);
            }
        }
    }
}
