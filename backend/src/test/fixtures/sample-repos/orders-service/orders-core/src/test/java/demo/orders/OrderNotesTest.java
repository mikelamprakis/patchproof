package demo.orders;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class OrderNotesTest {
    @Test
    void escapesHtml() {
        assertEquals("&lt;b&gt;fragile&lt;/b&gt;", OrderNotes.toHtml(" <b>fragile</b> "));
    }
}
