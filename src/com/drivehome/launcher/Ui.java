package com.drivehome.launcher;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.InsetDrawable;
import android.graphics.drawable.StateListDrawable;
import android.text.TextUtils;
import android.util.TypedValue;
import android.widget.TextView;

/**
 * Design tokens (palette, type scale, radii) and small view/drawable helpers for the "Cockpit" UI.
 * Everything is built in code.
 *
 * Language ("Precision"): an instrument, not a screen of widgets. Information (speed, time, date)
 * sits bare on a near-black background; anything touchable is a panel one step up (CARD), lit
 * from above: a faint top-to-bottom fall-off and a hairline highlight on its upper edge, like
 * glass catching light. Warm neutral greys, one warm accent (signal orange) used sparingly: the
 * speed, the next prayer, what is live now, the primary action. Typeface: Barlow (SIL OFL), from
 * California highway signs. No glow, no animation: every effect is static, drawn once.
 */
final class Ui {
    static final int BG = 0xFF08090A;
    static final int CARD = 0xFF141518;
    /** Panel fall-off: top and bottom of the CARD gradient. */
    static final int CARD_TOP = 0xFF18191C;
    static final int CARD_BOTTOM = 0xFF111214;
    /** The lit upper edge of panels (fades out by mid-height). */
    static final int EDGE = 0x24FFFFFF;
    static final int CARD_STROKE = 0xFF222326;
    static final int CARD_PRESSED = 0xFF24262A;
    static final int CARD_HALF_PRESSED = 0xFF1B1C20;
    static final int BUTTON = 0xFF1F2024;
    static final int BUTTON_PRESSED = 0xFF303236;
    /** The primary control of a group (play/pause): one more step up, still neutral. */
    static final int BUTTON_HI = 0xFF2A2C30;
    static final int BUTTON_HI_PRESSED = 0xFF3B3E43;
    static final int TEXT = 0xFFF3F2EF;
    /** Secondary text: 6.6:1 on BG, 5.9:1 on CARD. */
    static final int TEXT2 = 0xFF95938D;
    /** Placeholders / inactive marks only (never for text that must be read while driving). */
    static final int TEXT3 = 0xFF5A5853;
    static final int ACCENT = 0xFFFF7433;
    static final int ACCENT_PRESSED = 0xFFE05E20;
    /** Text and glyphs on an ACCENT surface. */
    static final int ON_ACCENT = 0xFF160800;
    /** Gauge: track hairline and tick marks. */
    static final int TRACK = 0xFF2A2B2E;
    static final int TICK = 0xFF4C4B48;
    static final int DIALOG = 0xFF141518;
    static final int DIALOG_STROKE = 0xFF2C2D31;
    static final int WHITE = 0xFFFFFFFF;

    // Type scale in dp (1dp = 1px on the head unit). Primary text 32 / secondary 24 follow the
    // Android-for-cars visual principles; labels that only repeat an icon may be 18.
    static final int T_SPEED = 160;
    static final int T_TIME = 96;
    static final int T_TITLE = 32;
    static final int T_BODY = 24;
    static final int T_LABEL = 18;

    /** Smallest touch target in dp (Android-for-cars minimum is 76 x 76). */
    static final int TOUCH = 76;

    /** Card corner radius in dp. */
    static final int RADIUS = 24;
    /** Radius of pressed plates inside cards / lists, in dp. */
    static final int RADIUS_SMALL = 16;

    private static Typeface sLight;
    private static Typeface sMedium;
    private static Typeface sRegular;

    private Ui() {}

    /** Loads the bundled typeface (Barlow); call before building any view. Falls back to the system's. */
    static void init(Context c) {
        if (sRegular != null) return;
        try {
            sLight = c.getResources().getFont(R.font.barlow_light);
            sRegular = c.getResources().getFont(R.font.barlow_regular);
            sMedium = c.getResources().getFont(R.font.barlow_medium);
        } catch (RuntimeException e) {
            sLight = sRegular = sMedium = null;
        }
    }

    static Typeface light() {
        if (sLight == null) sLight = Typeface.create("sans-serif-light", Typeface.NORMAL);
        return sLight;
    }

    static Typeface medium() {
        if (sMedium == null) sMedium = Typeface.create("sans-serif-medium", Typeface.NORMAL);
        return sMedium;
    }

    static Typeface regular() {
        if (sRegular == null) sRegular = Typeface.create("sans-serif", Typeface.NORMAL);
        return sRegular;
    }

    static int dp(Context c, float v) {
        return Math.round(v * c.getResources().getDisplayMetrics().density);
    }

    static GradientDrawable rounded(int color, float radius) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.RECTANGLE);
        d.setColor(color);
        d.setCornerRadius(radius);
        return d;
    }

    static GradientDrawable rounded(int color, float radius, int strokeColor, int strokeWidth) {
        GradientDrawable d = rounded(color, radius);
        d.setStroke(strokeWidth, strokeColor);
        return d;
    }

    /** Standard touchable surface: a lit panel. */
    static Drawable card(Context c) {
        return new Lit(CARD_TOP, CARD_BOTTOM, dp(c, RADIUS), Math.max(1, dp(c, 1)));
    }

    /** Sheet window background: the same lit panel. */
    static Drawable sheet(Context c) {
        return new Lit(CARD_TOP, CARD_BOTTOM, dp(c, RADIUS), Math.max(1, dp(c, 1)));
    }

    /**
     * A panel lit from above: a top-to-bottom fall-off and a 1px highlight on the upper edge that
     * fades out by mid-height. Shaders are built on a size change only.
     */
    static final class Lit extends Drawable {
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint edge = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF box = new RectF();
        private final int top;
        private final int bottom;
        private final float radius;

        Lit(int top, int bottom, float radius, float edgeWidth) {
            this.top = top;
            this.bottom = bottom;
            this.radius = radius;
            edge.setStyle(Paint.Style.STROKE);
            edge.setStrokeWidth(edgeWidth);
        }

        @Override
        protected void onBoundsChange(Rect b) {
            super.onBoundsChange(b);
            float half = edge.getStrokeWidth() / 2f;
            box.set(b.left + half, b.top + half, b.right - half, b.bottom - half);
            fill.setShader(new LinearGradient(0, b.top, 0, b.bottom, top, bottom, Shader.TileMode.CLAMP));
            edge.setShader(new LinearGradient(0, b.top, 0, b.top + Math.max(1, b.height() / 2), EDGE,
                    EDGE & 0x00FFFFFF, Shader.TileMode.CLAMP));
        }

        @Override
        public void draw(Canvas canvas) {
            canvas.drawRoundRect(box, radius, radius, fill);
            canvas.drawRoundRect(box, radius, radius, edge);
        }

        @Override
        public void setAlpha(int alpha) {
            fill.setAlpha(alpha);
            edge.setAlpha(alpha);
        }

        @Override
        public void setColorFilter(ColorFilter cf) {
            fill.setColorFilter(cf);
        }

        @Override
        public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }
    }

    /**
     * Plain pressed-state background (no ripple, no fade). normal == 0 means "draw nothing"
     * when not pressed (a fully transparent ColorDrawable skips drawing).
     */
    static StateListDrawable pressable(int normal, int pressed, float radius) {
        return states(rounded(pressed, radius),
                normal == 0 ? new ColorDrawable(Color.TRANSPARENT) : rounded(normal, radius));
    }

    /** Touchable card: stroked CARD that steps to CARD_PRESSED while pressed. */
    static StateListDrawable pressableCard(Context c) {
        return states(rounded(CARD_PRESSED, dp(c, RADIUS)), card(c));
    }

    /**
     * Touchable card that contains its own buttons: pressed is only a half step lighter plus a
     * brighter outline, so the buttons inside stay above the surface instead of sinking into it.
     */
    static StateListDrawable pressableCardWithControls(Context c) {
        float r = dp(c, RADIUS);
        return states(rounded(CARD_HALF_PRESSED, r, TICK, Math.max(2, dp(c, 2))), card(c));
    }

    /** Nothing when idle; a pressed plate inset from the view bounds (cells inside a shared card). */
    static StateListDrawable pressablePlate(int pressed, float radius, int inset) {
        return states(new InsetDrawable(rounded(pressed, radius), inset), new ColorDrawable(Color.TRANSPARENT));
    }

    private static StateListDrawable states(Drawable pressed, Drawable normal) {
        StateListDrawable s = new StateListDrawable();
        s.setEnterFadeDuration(0);
        s.setExitFadeDuration(0);
        s.addState(new int[] {android.R.attr.state_pressed}, pressed);
        s.addState(new int[0], normal);
        return s;
    }

    /** Single-line, ellipsized TextView with an exact pixel size (ignores font scale so the layout fits). */
    static TextView text(Context c, float px, int color, Typeface tf) {
        TextView t = new TextView(c);
        t.setTextSize(TypedValue.COMPLEX_UNIT_PX, px);
        t.setTextColor(color);
        t.setTypeface(tf);
        t.setIncludeFontPadding(false);
        t.setSingleLine(true);
        t.setEllipsize(TextUtils.TruncateAt.END);
        return t;
    }

    /** Avoids needless relayout/invalidate when the text did not change. */
    static void setText(TextView tv, CharSequence s) {
        if (!TextUtils.equals(tv.getText(), s)) tv.setText(s);
    }
}
