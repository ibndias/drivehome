package com.drivehome.launcher;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.text.TextPaint;
import android.text.TextUtils;
import android.view.View;

/**
 * One kajian in the list, two lines in three columns:
 * <pre>
 *   13:00          DAUROH AQIDAH: Cara Mudah Belajar Aqidah           2.3 km
 *   until 14:30    Ustadz … · Masjid Nurul Iman, Jakarta Selatan        now
 * </pre>
 * Flat view like RowView: text is fitted on bind / resize, onDraw allocates nothing.
 */
final class KajianRowView extends View {
    /** Row height in dp: two lines of body text with room around them. */
    static final int HEIGHT = 84;

    private final TextPaint startPaint = paint(Ui.medium(), Ui.TEXT);
    private final TextPaint notePaint = paint(Ui.regular(), Ui.TEXT2);
    private final TextPaint titlePaint = paint(Ui.medium(), Ui.TEXT);
    private final TextPaint whoPaint = paint(Ui.regular(), Ui.TEXT2);
    private final TextPaint kmPaint = paint(Ui.medium(), Ui.ACCENT);
    private final TextPaint statusPaint = paint(Ui.regular(), Ui.TEXT2);
    private final int pad;
    private final int gap;
    private final int timeWidth;
    private final int kmWidth;
    private final float lineHeight;
    private final float lineGap;
    private final float ascent;

    private String start = "";
    private String note = "";
    private String title = "";
    private String who = "";
    private String km = "";
    private String status = "";
    private String shownStart = "";
    private String shownNote = "";
    private String shownTitle = "";
    private String shownWho = "";

    KajianRowView(Context c) {
        super(c);
        float size = Ui.dp(c, Ui.T_BODY);
        for (TextPaint p : new TextPaint[] {startPaint, notePaint, titlePaint, whoPaint, kmPaint, statusPaint}) {
            p.setTextSize(size);
        }
        kmPaint.setTextAlign(Paint.Align.RIGHT);
        statusPaint.setTextAlign(Paint.Align.RIGHT);
        pad = Ui.dp(c, 20);
        gap = Ui.dp(c, 20);
        timeWidth = Ui.dp(c, 176);
        kmWidth = Ui.dp(c, 112);
        Paint.FontMetrics fm = titlePaint.getFontMetrics();
        ascent = fm.ascent;
        lineHeight = fm.descent - fm.ascent;
        lineGap = Ui.dp(c, 6);
        setBackground(Ui.pressable(0, Ui.BUTTON_PRESSED, Ui.dp(c, Ui.RADIUS_SMALL)));
    }

    private static TextPaint paint(android.graphics.Typeface tf, int color) {
        TextPaint p = new TextPaint(Paint.ANTI_ALIAS_FLAG | Paint.SUBPIXEL_TEXT_FLAG);
        p.setTypeface(tf);
        p.setColor(color);
        return p;
    }

    /** status: "now", "in 25 min" or "" (now = accent). */
    void bind(Kajian.Near n, String newStatus, boolean live) {
        Kajian.Item k = n.item;
        start = k.startLabel.isEmpty() ? "—" : k.startLabel;
        note = k.startNote;
        title = k.title();
        who = k.who();
        km = Kajian.distance(n.km);
        status = newStatus == null ? "" : newStatus;
        statusPaint.setColor(live ? Ui.ACCENT : Ui.TEXT2);
        setContentDescription(start + ", " + title + ", " + who + ", " + km);
        fit();
        invalidate();
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        fit();
    }

    private void fit() {
        int w = getWidth();
        if (w <= 0) return;
        float timeAvail = timeWidth;
        shownStart = ellipsize(start, startPaint, timeAvail);
        shownNote = ellipsize(note, notePaint, timeAvail);
        float mid = w - pad - timeWidth - gap - gap - kmWidth - pad;
        shownTitle = ellipsize(title, titlePaint, mid);
        shownWho = ellipsize(who, whoPaint, mid);
    }

    private static String ellipsize(String s, TextPaint p, float avail) {
        if (s.isEmpty() || avail <= 0) return s;
        return TextUtils.ellipsize(s, p, avail, TextUtils.TruncateAt.END).toString();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        int w = getWidth();
        float top = (getHeight() - 2 * lineHeight - lineGap) / 2f;
        float b1 = top - ascent;
        float b2 = b1 + lineHeight + lineGap;
        float x = pad;
        canvas.drawText(shownStart, x, b1, startPaint);
        if (!shownNote.isEmpty()) canvas.drawText(shownNote, x, b2, notePaint);
        x += timeWidth + gap;
        canvas.drawText(shownTitle, x, b1, titlePaint);
        canvas.drawText(shownWho, x, b2, whoPaint);
        float r = w - pad;
        canvas.drawText(km, r, b1, kmPaint);
        if (!status.isEmpty()) canvas.drawText(status, r, b2, statusPaint);
    }
}
