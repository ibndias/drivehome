package com.drivehome.launcher;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.text.TextPaint;
import android.text.TextUtils;
import android.view.View;

/**
 * The day's five prayer times as one row under the clock: name over time in five columns. The next
 * prayer (or the one that has just begun) sits on a plate with its name in the accent colour and
 * the time left beside it; prayers already past today are dimmed. Tap = the full schedule.
 *
 * Performance: one flat view, no children. Text widths and positions are computed only when the
 * schedule, the highlighted prayer or the size changes (a few times a day); the per-minute update
 * changes one short string and invalidates. onDraw allocates nothing.
 */
final class PrayerStrip extends View {
    static final int CELLS = 5;

    private final TextPaint namePaint = new TextPaint(Paint.ANTI_ALIAS_FLAG | Paint.SUBPIXEL_TEXT_FLAG);
    private final TextPaint hiNamePaint = new TextPaint(Paint.ANTI_ALIAS_FLAG | Paint.SUBPIXEL_TEXT_FLAG);
    private final TextPaint timePaint = new TextPaint(Paint.ANTI_ALIAS_FLAG | Paint.SUBPIXEL_TEXT_FLAG);
    private final TextPaint pastPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG | Paint.SUBPIXEL_TEXT_FLAG);
    private final TextPaint hiTimePaint = new TextPaint(Paint.ANTI_ALIAS_FLAG | Paint.SUBPIXEL_TEXT_FLAG);
    private final TextPaint notePaint = new TextPaint(Paint.ANTI_ALIAS_FLAG | Paint.SUBPIXEL_TEXT_FLAG);
    private final Paint platePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF plate = new RectF();
    private final Rect bounds = new Rect();
    private final float nameHeight;
    private final float timeHeight;
    private final float lineGap;
    private final float pad;
    private final float noteGap;
    private final float radius;

    private final String[] names = new String[CELLS];
    private final String[] times = new String[CELLS];
    private final float[] cellLeft = new float[CELLS];
    private final float[] cellWidth = new float[CELLS];
    private final float[] nameX = new float[CELLS];
    private final float[] timeX = new float[CELLS];
    private boolean hasSchedule;
    /** Index of the highlighted prayer, or -1. */
    private int highlight = -1;
    /** Prayers before this index are already past (dimmed). */
    private int firstUpcoming;
    private String note = "";
    /** Widest note this view will show (keeps the plate from changing width every minute). */
    private String noteTemplate = "";
    private float noteX;
    private String message = "";
    private String shownMessage = "";
    private float nameBaseline;
    private float timeBaseline;

    PrayerStrip(Context c) {
        super(c);
        namePaint.setTypeface(Ui.regular());
        namePaint.setTextSize(Ui.dp(c, Ui.T_BODY));
        namePaint.setColor(Ui.TEXT2);
        hiNamePaint.setTypeface(Ui.medium());
        hiNamePaint.setTextSize(Ui.dp(c, Ui.T_BODY));
        hiNamePaint.setColor(Ui.ACCENT);
        notePaint.setTypeface(Ui.regular());
        notePaint.setTextSize(Ui.dp(c, Ui.T_BODY));
        notePaint.setColor(Ui.TEXT);
        timePaint.setTypeface(Ui.regular());
        timePaint.setTextSize(Ui.dp(c, Ui.T_TITLE));
        timePaint.setColor(Ui.TEXT);
        pastPaint.set(timePaint);
        pastPaint.setColor(Ui.TEXT2);
        hiTimePaint.set(timePaint);
        hiTimePaint.setTypeface(Ui.medium());
        platePaint.setColor(Ui.CARD);
        namePaint.getTextBounds("Hg", 0, 1, bounds);
        nameHeight = bounds.height();
        timePaint.getTextBounds("0", 0, 1, bounds);
        timeHeight = bounds.height();
        lineGap = Ui.dp(c, 12);
        pad = Ui.dp(c, 14);
        noteGap = Ui.dp(c, 12);
        radius = Ui.dp(c, Ui.RADIUS_SMALL);
        setBackground(Ui.pressable(0, Ui.CARD_PRESSED, Ui.dp(c, Ui.RADIUS_SMALL)));
    }

    /** Names and formatted times of the five prayers (copied). No-op when nothing changed. */
    void setSchedule(String[] newNames, String[] newTimes, String newNoteTemplate) {
        boolean same = hasSchedule && message.isEmpty() && TextUtils.equals(noteTemplate, newNoteTemplate);
        for (int i = 0; i < CELLS && same; i++) {
            same = TextUtils.equals(names[i], newNames[i]) && TextUtils.equals(times[i], newTimes[i]);
        }
        if (same) return;
        for (int i = 0; i < CELLS; i++) {
            names[i] = newNames[i] == null ? "" : newNames[i];
            times[i] = newTimes[i] == null ? "" : newTimes[i];
        }
        noteTemplate = newNoteTemplate == null ? "" : newNoteTemplate;
        hasSchedule = true;
        message = "";
        updateDescription();
        fit();
        invalidate();
    }

    /**
     * index = the prayer to highlight (-1 for none), with its note ("in 1h 20m" / "now");
     * prayers before firstUpcoming are past. Only re-measures when the highlighted prayer moves.
     */
    void setState(int index, String newNote, int newFirstUpcoming) {
        if (newNote == null) newNote = "";
        if (index == highlight && newFirstUpcoming == firstUpcoming) {
            if (!newNote.equals(note)) {
                note = newNote;
                updateDescription();
                invalidate(); // the plate has a fixed width; only the text changes
            }
            return;
        }
        highlight = index;
        firstUpcoming = newFirstUpcoming;
        note = newNote;
        updateDescription();
        fit();
        invalidate();
    }

    /** Shown instead of the times (no position yet, no permission, polar day...). */
    void setMessage(String msg) {
        if (msg == null) msg = "";
        if (!hasSchedule && msg.equals(message)) return;
        hasSchedule = false;
        message = msg;
        highlight = -1;
        setContentDescription(msg);
        fit();
        invalidate();
    }

    private void updateDescription() {
        if (!hasSchedule) return;
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < CELLS; i++) {
            if (i > 0) b.append(", ");
            b.append(names[i]).append(' ').append(times[i]);
            if (i == highlight && !note.isEmpty()) b.append(" (").append(note).append(')');
        }
        setContentDescription(b.toString());
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        fit();
    }

    /** Column widths and text positions; never called from onDraw. */
    private void fit() {
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;
        float block = nameHeight + lineGap + timeHeight;
        nameBaseline = (h - block) / 2f + nameHeight;
        timeBaseline = nameBaseline + lineGap + timeHeight;
        if (!hasSchedule) {
            shownMessage = TextUtils.ellipsize(message, namePaint, Math.max(0, w - 2 * pad),
                    TextUtils.TruncateAt.END).toString();
            return;
        }
        // Equal columns, except that the highlighted one widens to fit "name  note" if needed.
        float base = w / (float) CELLS;
        float hiWidth = base;
        if (highlight >= 0) {
            float need = 2 * pad + hiNamePaint.measureText(names[highlight]) + noteGap
                    + notePaint.measureText(noteTemplate);
            hiWidth = Math.min(Math.max(base, need), w * 0.4f);
        }
        float other = highlight >= 0 ? (w - hiWidth) / (CELLS - 1) : base;
        float x = 0f;
        for (int i = 0; i < CELLS; i++) {
            float cw = i == highlight ? hiWidth : other;
            cellLeft[i] = x;
            cellWidth[i] = cw;
            float center = x + cw / 2f;
            timeX[i] = center - timePaint(i).measureText(times[i]) / 2f;
            if (i == highlight) {
                float group = hiNamePaint.measureText(names[i]) + noteGap + notePaint.measureText(noteTemplate);
                nameX[i] = center - group / 2f;
                noteX = nameX[i] + hiNamePaint.measureText(names[i]) + noteGap;
            } else {
                nameX[i] = center - namePaint.measureText(names[i]) / 2f;
            }
            x += cw;
        }
        if (highlight >= 0) {
            float inset = Ui.dp(getContext(), 4);
            plate.set(cellLeft[highlight] + inset, inset, cellLeft[highlight] + hiWidth - inset, h - inset);
        }
    }

    private TextPaint timePaint(int i) {
        if (i == highlight) return hiTimePaint;
        return i < firstUpcoming ? pastPaint : timePaint;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        if (!hasSchedule) {
            canvas.drawText(shownMessage, pad, (getHeight() + nameHeight) / 2f, namePaint);
            return;
        }
        if (highlight >= 0) canvas.drawRoundRect(plate, radius, radius, platePaint);
        for (int i = 0; i < CELLS; i++) {
            if (i == highlight) {
                canvas.drawText(names[i], nameX[i], nameBaseline, hiNamePaint);
                canvas.drawText(note, noteX, nameBaseline, notePaint);
            } else {
                canvas.drawText(names[i], nameX[i], nameBaseline, namePaint);
            }
            canvas.drawText(times[i], timeX[i], timeBaseline, timePaint(i));
        }
    }
}
