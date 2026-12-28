package org.abitware.docfinder.ui;

import org.abitware.docfinder.index.ExtractionFailures;
import org.abitware.docfinder.index.ExtractionFailures.Entry;
import org.abitware.docfinder.index.ExtractionFailures.Reason;
import org.abitware.docfinder.index.IndexSettings;
import org.abitware.docfinder.index.LuceneIndexer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.swing.*;
import java.awt.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

class ExtractionFailuresDialogTest {
    @TempDir Path temporary;

    @Test
    void shouldDescribeRetryState() {
        long now = 1_000_000L;
        assertEquals("Next retry in under 1 min", ExtractionFailuresDialog.statusText(entry(0, now + 30_000), null, now));
        assertEquals("Next retry in 2 min", ExtractionFailuresDialog.statusText(entry(1, now + 120_000), null, now));
        assertEquals("Waiting to retry", ExtractionFailuresDialog.statusText(entry(0, 0), null, now));
        assertEquals("Retrying now", ExtractionFailuresDialog.statusText(entry(0, 0), "/docs/a.pdf", now));
        assertEquals("Gave up after 3 retries", ExtractionFailuresDialog.statusText(entry(3, Long.MAX_VALUE), null, now));
        assertEquals("1 file without content", ExtractionFailuresDialog.countText(1));
        assertEquals("2 files without content", ExtractionFailuresDialog.countText(2));
    }

    private static Entry entry(int retries, long next) {
        return new Entry("/docs/a.pdf", 1, 1, Reason.TIMEOUT, retries, 1, next);
    }

    @Test
    void shouldListFailedFilesAndRequestRetry() throws Exception {
        assumeFalse(GraphicsEnvironment.isHeadless(), "needs a display");
        Path source = Files.createDirectory(temporary.resolve("source"));
        // 损坏的 PDF 会被真实解析器判为失败。
        Path broken = Files.writeString(source.resolve("broken.pdf"), "%PDF-1.7\nnot really a pdf");
        try (LuceneIndexer indexer = new LuceneIndexer(temporary.resolve("index"), new IndexSettings())) {
            indexer.indexFolder(source);
        }
        assertTrue(ExtractionFailures.snapshot().stream().anyMatch(e -> e.path().equals(broken.toString())));

        List<Collection<String>> requests = new ArrayList<>();
        SwingUtilities.invokeAndWait(() -> {
            ExtractionFailuresDialog dialog = new ExtractionFailuresDialog(null, requests::add, () -> null, path -> { });
            try {
                JTable table = find(dialog, JTable.class, null);
                int row = -1;
                for (int i = 0; i < table.getRowCount(); i++) {
                    if ("broken.pdf".equals(table.getValueAt(i, 0))
                            && source.toString().equals(table.getValueAt(i, 1))) row = i;
                }
                assertTrue(row >= 0, "failed file must be listed");
                assertEquals("Damaged or protected file", table.getValueAt(row, 2));
                JButton selected = find(dialog, JButton.class, "Retry Selected");
                assertFalse(selected.isEnabled());
                table.setRowSelectionInterval(row, row);
                assertTrue(selected.isEnabled());
                selected.doClick();
                assertEquals(1, table.getSelectedRowCount(), "refresh keeps the selection");
                find(dialog, JButton.class, "Retry All").doClick();
            } finally {
                dialog.dispose();
            }
        });
        assertEquals(List.of(broken.toString()), requests.get(0));
        assertNull(requests.get(1), "null requests every file");
    }

    private static <T extends Component> T find(Container root, Class<T> type, String text) {
        for (Component child : root.getComponents()) {
            if (type.isInstance(child) && (text == null || text.equals(((AbstractButton) child).getText()))) {
                return type.cast(child);
            }
            if (child instanceof Container) {
                T found = find((Container) child, type, text);
                if (found != null) return found;
            }
        }
        return null;
    }
}
