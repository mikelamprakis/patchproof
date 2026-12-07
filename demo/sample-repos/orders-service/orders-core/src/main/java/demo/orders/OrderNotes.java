package demo.orders;

import org.apache.commons.text.StringEscapeUtils;

/** Formats free-text order notes for display. */
public final class OrderNotes {
    private OrderNotes() {}

    public static String toHtml(String note) {
        return StringEscapeUtils.escapeHtml4(note == null ? "" : note.strip());
    }
}
