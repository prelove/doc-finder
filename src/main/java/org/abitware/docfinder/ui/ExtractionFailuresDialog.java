package org.abitware.docfinder.ui;

import org.abitware.docfinder.index.ExtractionFailures;

import javax.swing.*;
import javax.swing.table.AbstractTableModel;
import java.awt.*;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** 列出只有文件名可搜的文件、原因与重试状态，并允许手动重试。 */
class ExtractionFailuresDialog extends JDialog {
    private static final String[] COLUMNS = { "File", "Folder", "Reason", "Last tried", "Status" };

    private final Supplier<String> currentPath;
    private final FailuresModel model = new FailuresModel();
    private final JTable table = new JTable(model);
    private final JLabel summary = new JLabel(" ");
    private final JButton retrySelected = new JButton("Retry Selected");
    private final JButton retryAll = new JButton("Retry All");
    private final JButton reveal = new JButton("Reveal in Explorer");
    private final Timer refreshTimer = new Timer(1000, e -> refresh());

    /**
     * @param retry       接收要立即重试的路径；null 表示全部
     * @param currentPath 正在重试的路径，空闲时为 null
     */
    ExtractionFailuresDialog(Frame owner, Consumer<Collection<String>> retry, Supplier<String> currentPath,
                             Consumer<String> revealAction) {
        super(owner, "Files Without Content", false);
        this.currentPath = currentPath;
        setDefaultCloseOperation(DISPOSE_ON_CLOSE);

        JPanel top = new JPanel(new BorderLayout(0, 4));
        top.add(summary, BorderLayout.NORTH);
        top.add(new JLabel("Only the names of these files are searchable until their text is extracted."),
                BorderLayout.SOUTH);

        table.setFillsViewportHeight(true);
        table.setAutoCreateRowSorter(true);
        int[] widths = { 200, 320, 200, 90, 190 };
        for (int i = 0; i < widths.length; i++) table.getColumnModel().getColumn(i).setPreferredWidth(widths[i]);
        table.getSelectionModel().addListSelectionListener(e -> updateButtons());

        retrySelected.addActionListener(e -> { retry.accept(selectedPaths()); refresh(); });
        retryAll.addActionListener(e -> { retry.accept(null); refresh(); });
        reveal.addActionListener(e -> revealAction.accept(selectedPaths().get(0)));
        JButton close = new JButton("Close");
        close.addActionListener(e -> dispose());
        JPanel buttons = new JPanel(new FlowLayout(FlowLayout.RIGHT, 6, 0));
        buttons.add(reveal);
        buttons.add(retrySelected);
        buttons.add(retryAll);
        buttons.add(close);

        JPanel content = new JPanel(new BorderLayout(0, 8));
        content.setBorder(BorderFactory.createEmptyBorder(10, 10, 10, 10));
        content.add(top, BorderLayout.NORTH);
        content.add(new JScrollPane(table), BorderLayout.CENTER);
        content.add(buttons, BorderLayout.SOUTH);
        setContentPane(content);
        refresh();
        setSize(1020, 420);
        setLocationRelativeTo(owner);
    }

    @Override
    public void setVisible(boolean visible) {
        if (visible) {
            refresh();
            refreshTimer.start();
        }
        super.setVisible(visible);
    }

    @Override
    public void dispose() {
        refreshTimer.stop();
        super.dispose();
    }

    /** 重新读取登记表，并保留用户的选中行。 */
    private void refresh() {
        List<ExtractionFailures.Entry> entries = ExtractionFailures.snapshot();
        summary.setText(entries.isEmpty() ? "Every indexed file has its content." : countText(entries.size()));
        List<Row> rows = new ArrayList<>(entries.size());
        String active = currentPath.get();
        long now = System.currentTimeMillis();
        for (ExtractionFailures.Entry entry : entries) rows.add(Row.of(entry, active, now));
        if (!rows.equals(model.rows)) {
            Set<String> selected = new HashSet<>(selectedPaths());
            model.setRows(rows);
            for (int i = 0; i < rows.size(); i++) {
                if (selected.contains(rows.get(i).path)) {
                    int view = table.convertRowIndexToView(i);
                    table.addRowSelectionInterval(view, view);
                }
            }
        }
        updateButtons();
    }

    private List<String> selectedPaths() {
        List<String> paths = new ArrayList<>();
        for (int view : table.getSelectedRows()) paths.add(model.rows.get(table.convertRowIndexToModel(view)).path);
        return paths;
    }

    private void updateButtons() {
        int selected = table.getSelectedRowCount();
        retrySelected.setEnabled(selected > 0);
        reveal.setEnabled(selected == 1);
        retryAll.setEnabled(!model.rows.isEmpty());
    }

    static String countText(int count) {
        if (count >= ExtractionFailures.MAX_ENTRIES) return ExtractionFailures.MAX_ENTRIES + "+ files without content";
        return count == 1 ? "1 file without content" : count + " files without content";
    }

    static String reasonText(ExtractionFailures.Reason reason) {
        return switch (reason) {
            case TIMEOUT -> "Timed out";
            case PARSE_ERROR -> "Damaged or protected file";
            case READ_ERROR -> "Could not be read";
            case NOT_ATTEMPTED -> "Skipped: extraction was overloaded";
        };
    }

    static String statusText(ExtractionFailures.Entry entry, String activePath, long now) {
        if (entry.path().equals(activePath)) return "Retrying now";
        if (entry.exhausted()) return "Gave up after " + entry.retries() + " retries";
        long seconds = (entry.nextRetryAt() - now + 999) / 1000;
        if (seconds <= 0) return "Waiting to retry";
        return seconds < 60 ? "Next retry in under 1 min" : "Next retry in " + (seconds + 59) / 60 + " min";
    }

    private record Row(String path, String name, String folder, String reason, String lastTried, String status) {
        static Row of(ExtractionFailures.Entry entry, String activePath, long now) {
            java.io.File file = new java.io.File(entry.path());
            return new Row(entry.path(), file.getName(), file.getParent() == null ? "" : file.getParent(),
                    reasonText(entry.reason()),
                    entry.failedAt() == 0L ? "" : new SimpleDateFormat("HH:mm:ss").format(new Date(entry.failedAt())),
                    statusText(entry, activePath, now));
        }
    }

    private static final class FailuresModel extends AbstractTableModel {
        private List<Row> rows = new ArrayList<>();

        void setRows(List<Row> rows) {
            this.rows = rows;
            fireTableDataChanged();
        }

        @Override public int getRowCount() { return rows.size(); }
        @Override public int getColumnCount() { return COLUMNS.length; }
        @Override public String getColumnName(int column) { return COLUMNS[column]; }
        @Override public Object getValueAt(int rowIndex, int column) {
            Row row = rows.get(rowIndex);
            return switch (column) {
                case 0 -> row.name;
                case 1 -> row.folder;
                case 2 -> row.reason;
                case 3 -> row.lastTried;
                default -> row.status;
            };
        }
    }
}
