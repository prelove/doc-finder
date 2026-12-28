package org.abitware.docfinder.ui;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.swing.*;
import java.awt.*;
import java.awt.event.MouseEvent;
import java.awt.event.MouseWheelEvent;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

class LogViewerTest {
    @TempDir Path temporary;
    private Path log;
    private LogViewer viewer;
    private JTextArea area;
    private JScrollPane scroll;
    private JCheckBox autoScroll;
    private int written;

    @BeforeEach
    void setUp() throws Exception {
        assumeFalse(GraphicsEnvironment.isHeadless(), "needs a display");
        log = temporary.resolve("docfinder.log");
        write(3000);
        onUi(() -> {
            viewer = new LogViewer(null, log);
            area = find(viewer.getContentPane(), JTextArea.class, null);
            scroll = find(viewer.getContentPane(), JScrollPane.class, null);
            autoScroll = find(viewer.getContentPane(), JCheckBox.class, null);
            viewer.setVisible(true);
            return null;
        });
        awaitLine("line 2999");
    }

    @AfterEach
    void tearDown() throws Exception {
        if (viewer != null) onUi(() -> { viewer.dispose(); return null; });
    }

    @Test
    void shouldFollowNewLinesAndKeepTailLength() throws Exception {
        assertTrue(onUi(this::atBottom));
        write(50);
        awaitLine("line 3049");
        assertTrue(onUi(this::atBottom));
        assertTrue(onUi(area::getText).startsWith("line 2050 "));
    }

    @Test
    void shouldHoldViewAfterScrollingUpUntilBackAtBottom() throws Exception {
        onUi(() -> { scroll.getVerticalScrollBar().setValue(3000); return null; });
        String shown = onUi(this::firstVisibleLine);
        assertFalse(onUi(autoScroll::isSelected));
        write(500);
        awaitLine("line 3499");
        assertEquals(3000, onUi(() -> scroll.getVerticalScrollBar().getValue()));
        assertEquals(shown, onUi(this::firstVisibleLine));

        onUi(() -> {
            JScrollBar bar = scroll.getVerticalScrollBar();
            bar.setValue(bar.getMaximum());
            return null;
        });
        assertTrue(onUi(autoScroll::isSelected));
        write(10);
        awaitLine("line 3509");
        assertTrue(onUi(this::atBottom));
    }

    @Test
    void shouldFollowAgainAfterWheelingToBottom() throws Exception {
        onUi(() -> { wheel(-5); return null; });
        assertFalse(onUi(autoScroll::isSelected));
        write(200);
        awaitLine("line 3199");
        // 恢复跟随时会裁掉旧行，由此产生的滚动不能又被当成用户滚动。
        onUi(() -> {
            for (int i = 0; i < 500 && !atBottom(); i++) wheel(1);
            return null;
        });
        onUi(() -> null);
        assertTrue(onUi(autoScroll::isSelected));
        write(10);
        awaitLine("line 3209");
        assertTrue(onUi(this::atBottom));
        assertTrue(onUi(area::getText).startsWith("line 2210 "));
    }

    @Test
    void shouldKeepSelectionWhileLinesArrive() throws Exception {
        String selected = onUi(() -> {
            int start = area.getText().indexOf("line 2990 ");
            area.select(start, start + 9);
            return area.getSelectedText();
        });
        assertFalse(onUi(autoScroll::isSelected));
        write(1500);
        awaitLine("line 4499");
        assertEquals("line 2990", selected);
        assertEquals(selected, onUi(area::getSelectedText));
        assertFalse(onUi(this::atBottom));

        onUi(() -> { autoScroll.doClick(); return null; });
        assertTrue(onUi(this::atBottom));
        assertTrue(onUi(area::getText).startsWith("line 3500 "));
    }

    @Test
    void shouldKeepPlaceWhenShowingMore() throws Exception {
        onUi(() -> { scroll.getVerticalScrollBar().setValue(0); return null; });
        assertEquals("line 2000", onUi(this::firstVisibleLine));
        onUi(() -> { find(viewer.getContentPane(), JButton.class, "Show More (+1000)").doClick(); return null; });
        await(() -> area.getText().startsWith("line 1000 "));
        assertEquals("line 2000", onUi(this::firstVisibleLine));
    }

    private void write(int lines) throws Exception {
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < lines; i++) text.append("line ").append(written++).append(" 内容\r\n");
        Files.writeString(log, text, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    private void awaitLine(String prefix) throws Exception {
        await(() -> area.getText().contains(prefix + " "));
        // 等布局完成后排队的滚动也执行完。
        onUi(() -> null);
        onUi(() -> null);
    }

    private static void await(Callable<Boolean> condition) throws Exception {
        long deadline = System.nanoTime() + 10_000_000_000L;
        while (!onUi(condition)) {
            assertTrue(System.nanoTime() < deadline, "timed out");
            Thread.sleep(50);
        }
    }

    private void wheel(int notches) {
        scroll.dispatchEvent(new MouseWheelEvent(scroll, MouseEvent.MOUSE_WHEEL, System.currentTimeMillis(), 0,
                100, 100, 0, false, MouseWheelEvent.WHEEL_UNIT_SCROLL, 3, notches));
    }

    private boolean atBottom() {
        JScrollBar bar = scroll.getVerticalScrollBar();
        return bar.getValue() + bar.getVisibleAmount() == bar.getMaximum();
    }

    private String firstVisibleLine() throws Exception {
        int row = area.getLineOfOffset(area.viewToModel2D(scroll.getViewport().getViewPosition()));
        String text = area.getText(area.getLineStartOffset(row), 20);
        return text.substring(0, text.indexOf(' ', 5));
    }

    private static <T> T onUi(Callable<T> action) throws Exception {
        FutureTask<T> task = new FutureTask<>(action);
        SwingUtilities.invokeAndWait(task);
        return task.get();
    }

    private static <T extends Component> T find(Container root, Class<T> type, String text) {
        for (Component child : root.getComponents()) {
            if (type.isInstance(child) && (text == null || text.equals(((AbstractButton) child).getText()))) {
                return type.cast(child);
            }
            if (child instanceof Container container) {
                T found = find(container, type, text);
                if (found != null) return found;
            }
        }
        return null;
    }
}
