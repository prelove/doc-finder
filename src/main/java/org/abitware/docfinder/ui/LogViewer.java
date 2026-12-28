package org.abitware.docfinder.ui;

import org.abitware.docfinder.ui.log.LogTailer;
import org.abitware.docfinder.util.AppPaths;

import javax.swing.*;
import javax.swing.text.BadLocationException;
import javax.swing.text.DefaultCaret;
import java.awt.*;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.io.IOException;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 像 tail -f 一样持续追加日志。向上滚动、点击或选中文字会定住画面，
 * 新内容仍追加在下方；滚回底部或勾选 Auto-scroll 后继续跟随。
 */
public class LogViewer extends JFrame {
    private static final int DEFAULT_TAIL_LINES = 1000;
    private static final int POLL_MILLIS = 500;
    /** 定住期间最多额外保留的行数，超过后暂停读取，恢复跟随时再补上。 */
    private static final int MAX_PAUSED_LINES = 20_000;

    private final JTextArea logArea = new JTextArea();
    private final JScrollPane scroll = new JScrollPane(logArea);
    private final BoundedRangeModel vertical = scroll.getVerticalScrollBar().getModel();
    private final JCheckBox autoScroll = new JCheckBox("Auto-scroll", true);
    private final JLabel status = new JLabel(" ");

    private final Path logFile;
    private final LogTailer tailer;
    /** 所有文件读取都在这一个后台线程上，结果按顺序交回界面线程。 */
    private final ScheduledExecutorService reader = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "log-viewer");
        thread.setDaemon(true);
        return thread;
    });

    private volatile int tailLines = DEFAULT_TAIL_LINES;
    private volatile boolean readingSuspended;
    private boolean loaded;
    private boolean following = true;
    /** 程序自己改动文本或滚动时为 true，此时的滚动和光标事件不是用户操作。 */
    private boolean adjusting;
    private int newLines;
    private int lastMaximum;
    private int lastExtent;
    private String error;

    public LogViewer(JFrame parent) {
        this(parent, AppPaths.getBaseDir().resolve("logs").resolve("docfinder.log"));
    }

    LogViewer(JFrame parent, Path logFile) {
        this.logFile = logFile;
        this.tailer = new LogTailer(logFile);
        setTitle("DocFinder Logs");
        setDefaultCloseOperation(WindowConstants.DISPOSE_ON_CLOSE);
        setSize(900, 560);
        setLocationRelativeTo(parent);

        logArea.setEditable(false);
        logArea.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
        // 追加内容时光标不动，否则选区会丢失、画面会跳走。
        DefaultCaret caret = new DefaultCaret() {
            @Override
            protected void adjustVisibility(Rectangle bounds) {
                // 该调用是延后执行的，跟随时可能指向已过时的位置。
                if (!following) super.adjustVisibility(bounds);
            }
        };
        caret.setUpdatePolicy(DefaultCaret.NEVER_UPDATE);
        logArea.setCaret(caret);
        logArea.addCaretListener(e -> {
            boolean atEnd = e.getDot() == e.getMark() && e.getDot() == logArea.getDocument().getLength();
            if (!adjusting && !atEnd) setFollowing(false);
        });
        logArea.addMouseListener(new MouseAdapter() {
            @Override
            public void mousePressed(MouseEvent e) {
                setFollowing(false);
            }
        });
        vertical.addChangeListener(e -> onScroll());

        JButton refresh = new JButton("Refresh");
        refresh.addActionListener(e -> reload());

        JButton showMore = new JButton("Show More (+1000)");
        showMore.addActionListener(e -> showMore());

        JButton resetTail = new JButton("Reset Tail");
        resetTail.addActionListener(e -> {
            tailLines = DEFAULT_TAIL_LINES;
            reload();
        });

        JButton clear = new JButton("Clear");
        clear.setToolTipText("Clear current viewer text (does not delete log file)");
        clear.addActionListener(e -> {
            adjust(() -> logArea.setText(""));
            setFollowing(true);
        });

        autoScroll.setToolTipText("Scroll up or click the text to hold the view; scroll to the bottom to follow again");
        autoScroll.addActionListener(e -> setFollowing(autoScroll.isSelected()));

        JPanel top = new JPanel(new FlowLayout(FlowLayout.LEFT));
        top.add(refresh);
        top.add(showMore);
        top.add(resetTail);
        top.add(clear);
        top.add(autoScroll);

        // 路径可能很长，单独占一行，空间不够时以省略号结尾。
        JLabel fileLabel = new JLabel("File: " + logFile);
        fileLabel.setToolTipText(logFile.toString());
        JPanel bottom = new JPanel(new BorderLayout(16, 0));
        bottom.setBorder(BorderFactory.createEmptyBorder(4, 8, 4, 8));
        bottom.add(fileLabel, BorderLayout.CENTER);
        bottom.add(status, BorderLayout.EAST);

        add(top, BorderLayout.NORTH);
        add(scroll, BorderLayout.CENTER);
        add(bottom, BorderLayout.SOUTH);

        reader.scheduleWithFixedDelay(this::poll, 0, POLL_MILLIS, TimeUnit.MILLISECONDS);
    }

    @Override
    public void dispose() {
        reader.shutdown();
        super.dispose();
    }

    // ---- 后台线程 ----

    private void poll() {
        if (readingSuspended) return;
        read(() -> {
            LogTailer.Chunk chunk = loaded ? tailer.poll(tailLines) : tailer.tail(tailLines);
            loaded = true;
            return () -> show(chunk);
        });
    }

    private void read(LogRead operation) {
        Runnable update;
        try {
            Runnable result = operation.run();
            update = () -> {
                error = null;
                result.run();
                updateStatus();
            };
        } catch (NoSuchFileException ex) {
            update = () -> showError("Log file not found yet");
        } catch (IOException | RuntimeException ex) {
            update = () -> showError("Failed to read logs: " + ex.getMessage());
        }
        SwingUtilities.invokeLater(update);
    }

    private interface LogRead {
        Runnable run() throws IOException;
    }

    // ---- 界面线程 ----

    private void reload() {
        setFollowing(true);
        reader.execute(() -> read(() -> {
            LogTailer.Chunk chunk = tailer.tail(tailLines);
            loaded = true;
            return () -> show(chunk);
        }));
    }

    private void showMore() {
        int wanted = Math.max(tailLines, lineCount()) + 1000;
        tailLines = wanted;
        reader.execute(() -> read(() -> {
            String text = tailer.history(wanted);
            return () -> showHistory(text);
        }));
    }

    private void show(LogTailer.Chunk chunk) {
        if (chunk.isEmpty()) return;
        adjust(() -> {
            if (chunk.reset()) logArea.setText(chunk.text());
            else logArea.append(chunk.text());
            scroll.validate();
        });
        if (!chunk.reset()) {
            if (!following) newLines += (int) chunk.text().chars().filter(c -> c == '\n').count();
        }
        if (following) {
            trimAndScrollToBottom();
        } else {
            readingSuspended = lineCount() > tailLines + MAX_PAUSED_LINES;
        }
    }

    /** 历史与当前内容的末尾相同，因此保持到底部的距离就能让画面停在原处。 */
    private void showHistory(String text) {
        if (text == null || text.length() <= logArea.getDocument().getLength()) return;
        scroll.validate();
        int fromBottom = vertical.getMaximum() - vertical.getValue();
        int left = scroll.getHorizontalScrollBar().getValue();
        // 先离开跟随状态，用户点这个按钮是为了看历史。
        setFollowing(false);
        adjust(() -> {
            logArea.setText(text);
            scroll.validate();
            vertical.setValue(vertical.getMaximum() - fromBottom);
            scroll.getHorizontalScrollBar().setValue(left);
        });
    }

    private void showError(String message) {
        error = message;
        updateStatus();
    }

    private void setFollowing(boolean follow) {
        autoScroll.setSelected(follow);
        if (follow != following) {
            following = follow;
            newLines = 0;
            if (follow) {
                readingSuspended = false;
                // 清除选区，避免随后裁剪旧行时选区指向别的文字。
                adjust(() -> logArea.setCaretPosition(logArea.getDocument().getLength()));
                trimAndScrollToBottom();
            }
        }
        updateStatus();
    }

    /** 只有用户滚动才切换跟随状态；内容增减或窗口缩放引起的变化不算。 */
    private void onScroll() {
        boolean resized = vertical.getMaximum() != lastMaximum || vertical.getExtent() != lastExtent;
        lastMaximum = vertical.getMaximum();
        lastExtent = vertical.getExtent();
        if (adjusting) return;
        if (resized) {
            if (following) SwingUtilities.invokeLater(() -> {
                if (following) trimAndScrollToBottom();
            });
            return;
        }
        boolean atBottom = vertical.getValue() + vertical.getExtent() >= vertical.getMaximum();
        if (!atBottom) {
            setFollowing(false);
        } else if (logArea.getSelectionStart() == logArea.getSelectionEnd()) {
            setFollowing(true);
        }
    }

    private void trimAndScrollToBottom() {
        adjust(() -> {
            trim();
            scroll.validate();
            vertical.setValue(vertical.getMaximum());
        });
    }

    private void adjust(Runnable change) {
        boolean outer = adjusting;
        adjusting = true;
        try {
            change.run();
        } finally {
            adjusting = outer;
        }
    }

    private void trim() {
        int excess = lineCount() - tailLines;
        if (excess <= 0) return;
        try {
            logArea.replaceRange("", 0, logArea.getLineStartOffset(excess));
        } catch (BadLocationException ex) {
            throw new IllegalStateException(ex);
        }
    }

    /** 文本总以换行结尾，JTextArea 会多算一个空行。 */
    private int lineCount() {
        return logArea.getLineCount() - 1;
    }

    private void updateStatus() {
        String text;
        if (error != null) {
            text = error;
        } else if (following) {
            text = "Following, " + lineCount() + " lines";
        } else {
            text = "Paused, " + newLines + (readingSuspended ? "+" : "") + " new lines below";
        }
        status.setText(text);
    }
}
