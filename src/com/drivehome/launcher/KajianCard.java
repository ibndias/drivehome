package com.drivehome.launcher;

import android.content.Context;
import android.view.Gravity;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.List;

/**
 * The home screen's kajian panel, in the media card's place: the next two kajian near here
 * (tap = details and Navigate) and "All kajian near you" (the full list, tomorrow, other orders).
 * Without a list yet (no GPS, loading, no internet) a message takes the two rows' place.
 *
 * Rebound once a minute; binding only re-fits text and invalidates, nothing re-lays out.
 */
final class KajianCard extends LinearLayout {
    interface Host {
        void onKajianPick(Kajian.Near n);

        void onKajianAll();
    }

    static final int ROWS = 2;

    private final KajianRowView[] rows = new KajianRowView[ROWS];
    private final Kajian.Near[] shown = new Kajian.Near[ROWS];
    private final TextView message;
    private final RowView all;
    private final Sheet.Row allRow;

    KajianCard(Context c, final Host host) {
        super(c);
        setOrientation(VERTICAL);
        setBackground(Ui.card(c));
        int p = Ui.dp(c, 6);
        setPadding(p, p, p, p);
        float r = Ui.dp(c, Ui.RADIUS_SMALL);
        for (int i = 0; i < ROWS; i++) {
            final int index = i;
            KajianRowView row = new KajianRowView(c);
            row.setBackground(Ui.pressable(0, Ui.CARD_PRESSED, r));
            row.setOnClickListener(v -> {
                if (shown[index] != null) host.onKajianPick(shown[index]);
            });
            row.setVisibility(GONE);
            addView(row, new LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f));
            rows[i] = row;
        }
        message = Ui.text(c, Ui.dp(c, Ui.T_BODY), Ui.TEXT2, Ui.regular());
        message.setGravity(Gravity.CENTER);
        message.setSingleLine(false);
        message.setMaxLines(2);
        message.setPadding(Ui.dp(c, 20), 0, Ui.dp(c, 20), 0);
        message.setBackground(Ui.pressable(0, Ui.CARD_PRESSED, r));
        message.setOnClickListener(v -> host.onKajianAll()); // opening the list also retries
        addView(message, new LayoutParams(LayoutParams.MATCH_PARENT, 0, 2f));

        allRow = new Sheet.Row("All kajian near you", null);
        allRow.noteColor = Ui.ACCENT;
        all = new RowView(c);
        all.setBackground(Ui.pressable(0, Ui.CARD_PRESSED, r));
        all.setOnClickListener(v -> host.onKajianAll());
        all.bind(allRow);
        addView(all, new LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f));
    }

    /** Up to two kajian; live = today (show "now" / "in 25 min"). note = beside "All kajian near you". */
    void show(List<Kajian.Near> list, long now, boolean live, String note) {
        for (int i = 0; i < ROWS; i++) {
            Kajian.Near n = i < list.size() ? list.get(i) : null;
            shown[i] = n;
            if (n == null) {
                rows[i].setVisibility(INVISIBLE); // keeps its slot
                continue;
            }
            rows[i].bind(n, live ? n.item.status(now) : "", live && n.item.ongoing(now));
            rows[i].setVisibility(VISIBLE);
        }
        message.setVisibility(GONE);
        setNote(note);
    }

    /** No list to show: the message in the rows' place. */
    void showMessage(String text, String note) {
        for (int i = 0; i < ROWS; i++) {
            shown[i] = null;
            rows[i].setVisibility(GONE);
        }
        Ui.setText(message, text);
        message.setVisibility(VISIBLE);
        setNote(note);
    }

    private void setNote(String note) {
        String n = note == null || note.isEmpty() ? null : note;
        if (n == null ? allRow.note != null : !n.equals(allRow.note)) {
            allRow.note = n;
            all.bind(allRow);
        }
    }
}
