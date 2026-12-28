package org.abitware.docfinder.ui.components;

import java.awt.Desktop;
import java.awt.FlowLayout;
import java.awt.Toolkit;
import java.awt.event.KeyEvent;
import java.io.File;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import javax.swing.*;

/**
 * 菜单栏组件，包含所有菜单项和动作
 */
public class MenuBarPanel extends JMenuBar {
    private MenuListener menuListener;
    private JCheckBoxMenuItem liveWatchToggle;
    private JCheckBoxMenuItem netPollToggle;
    private JCheckBoxMenuItem webServerToggle;
    private JMenuItem openWebItem;
    private JCheckBoxMenuItem showScoreToggle;

    public interface MenuListener {
        void onManageSources();

        void onIndexAllSources();

        void onShowIndexingSettings();

        void onRebuildIndex();

        void onExportResults();

        void onClearHistory();

        void onToggleLiveWatch();

        void onToggleNetworkPolling();

        void onPollNow();

        void onShowUsage();

        void onExit();
        void onShowLogViewer();

        /** Called when the user asks which files are missing their content. */
        void onShowExtractionFailures();

        /** Called when the user toggles the web server menu item. */
        void onToggleWebServer();

        /** Called when the user clicks "Open Web Interface…". */
        void onOpenWebInterface();

        /** Called when the user clicks "Web Server Port…". */
        void onShowWebPortSettings();

        /** Called when the user toggles the Score column visibility. */
        void onToggleScoreColumn(boolean visible);
    }

    public MenuBarPanel() {
        buildFileMenu();
        buildViewMenu();
        buildThemeMenu();
        buildHelpMenu();
    }

    private void buildFileMenu() {
        JMenu file = new JMenu("File");

        JMenuItem sourcesItem = new JMenuItem("Manage Sources...");
        sourcesItem.addActionListener(e -> {
            if (menuListener != null) menuListener.onManageSources();
        });
        file.add(sourcesItem);

        JMenuItem indexAllItem = new JMenuItem("Index All Sources");
        indexAllItem.setToolTipText("Build/update the index for all configured sources");
        indexAllItem.addActionListener(e -> {
            if (menuListener != null) menuListener.onIndexAllSources();
        });
        file.add(indexAllItem);

        JMenuItem idxSettings = new JMenuItem("Indexing Settings...");
        idxSettings.setToolTipText("Tweak parsing limits, extensions, and exclude patterns");
        idxSettings.addActionListener(e -> {
            if (menuListener != null) menuListener.onShowIndexingSettings();
        });
        file.add(idxSettings);

        JMenuItem rebuildItem = new JMenuItem("Rebuild Index (Full)");
        rebuildItem.setToolTipText("Delete and rebuild the index from all sources");
        rebuildItem.addActionListener(e -> {
            if (menuListener != null) menuListener.onRebuildIndex();
        });
        file.add(rebuildItem);

        JMenuItem failuresItem = new JMenuItem("Files Without Content...");
        failuresItem.setToolTipText("Show files whose text could not be extracted, and retry them");
        failuresItem.addActionListener(e -> {
            if (menuListener != null) menuListener.onShowExtractionFailures();
        });
        file.add(failuresItem);

        file.addSeparator();

        JMenuItem exportCsv = new JMenuItem("Export Results to CSV...");
        exportCsv.addActionListener(e -> {
            if (menuListener != null) menuListener.onExportResults();
        });
        file.add(exportCsv);

        file.addSeparator();

        JMenuItem clearHist = new JMenuItem("Clear Search History...");
        clearHist.setToolTipText("Remove all saved queries (keeps the index intact)");
        // Java 8 的快捷键写法：getMenuShortcutKeyMask() + SHIFT_MASK
        clearHist.setAccelerator(KeyStroke.getKeyStroke(KeyEvent.VK_DELETE,
                Toolkit.getDefaultToolkit().getMenuShortcutKeyMask() | KeyEvent.SHIFT_MASK));
        clearHist.addActionListener(e -> {
            if (menuListener != null) menuListener.onClearHistory();
        });
        file.add(clearHist);

        file.addSeparator();

        liveWatchToggle = new JCheckBoxMenuItem("Enable Live Watch (Local)");
        liveWatchToggle.addActionListener(e -> {
            if (menuListener != null) menuListener.onToggleLiveWatch();
        });
        file.add(liveWatchToggle);

        netPollToggle = new JCheckBoxMenuItem("Enable Network Polling");
        netPollToggle.addActionListener(e -> {
            if (menuListener != null) menuListener.onToggleNetworkPolling();
        });
        file.add(netPollToggle);

        JMenuItem pollNow = new JMenuItem("Poll Network Sources Now");
        pollNow.setToolTipText("Run one-time network polling in the background");
        pollNow.addActionListener(e -> {
            if (menuListener != null) menuListener.onPollNow();
        });
        file.add(pollNow);

        file.addSeparator();

        webServerToggle = new JCheckBoxMenuItem("Enable Web Server");
        webServerToggle.setToolTipText("Start or stop the embedded HTTP server for browser-based search");
        webServerToggle.addActionListener(e -> {
            if (menuListener != null) menuListener.onToggleWebServer();
        });
        file.add(webServerToggle);

        openWebItem = new JMenuItem("Open Web Interface…");
        openWebItem.setToolTipText("Open the web search interface in the default browser");
        openWebItem.setEnabled(false);
        openWebItem.addActionListener(e -> {
            if (menuListener != null) menuListener.onOpenWebInterface();
        });
        file.add(openWebItem);

        JMenuItem webPortItem = new JMenuItem("Web Server Port…");
        webPortItem.setToolTipText("Change the port the embedded web server listens on (default 7070)");
        webPortItem.addActionListener(e -> {
            if (menuListener != null) menuListener.onShowWebPortSettings();
        });
        file.add(webPortItem);

        file.addSeparator();

        JMenuItem exitItem = new JMenuItem("Exit");
        // Java 8：使用 getMenuShortcutKeyMask()（Win=Ctrl, macOS=Cmd）
        exitItem.setAccelerator(
                KeyStroke.getKeyStroke(KeyEvent.VK_Q, Toolkit.getDefaultToolkit().getMenuShortcutKeyMask()));

        exitItem.addActionListener(e -> {
            if (menuListener != null) menuListener.onExit();
        });

        file.add(exitItem);
        add(file);
    }

    private void buildViewMenu() {
        JMenu view = new JMenu("View");

        showScoreToggle = new JCheckBoxMenuItem("Show Score Column");
        showScoreToggle.setToolTipText("Show or hide the Lucene relevance score column in results");
        showScoreToggle.setSelected(false); // default hidden; caller sets correct state
        showScoreToggle.addActionListener(e -> {
            if (menuListener != null) menuListener.onToggleScoreColumn(showScoreToggle.isSelected());
        });
        view.add(showScoreToggle);

        add(view);
    }

    private void buildThemeMenu() {
        add(org.abitware.docfinder.ui.ThemeUtil.buildThemeMenu());
    }

    private void buildHelpMenu() {
        JMenu help = new JMenu("Help");

        JMenuItem usage = new JMenuItem("Usage Guide");
        usage.addActionListener(e -> {
            if (menuListener != null) menuListener.onShowUsage();
        });

        JMenuItem viewLog = new JMenuItem("View Log");
        viewLog.addActionListener(e -> {
            if (menuListener != null) menuListener.onShowLogViewer();
        });
        help.add(viewLog);

        JMenuItem about = new JMenuItem("About DocFinder");
        about.addActionListener(e -> JOptionPane.showMessageDialog(null,
                "DocFinder\n\nLocal file name & content search.\n- Read-only indexing\n- Lucene + Tika\n- Java 8+\n",
                "About", JOptionPane.INFORMATION_MESSAGE));
        help.add(usage);
        help.add(about);
        add(help);
    }

    /**
     * Sets the menu listener for handling menu events.
     * 
     * @param listener the menu listener
     */
    public void setMenuListener(MenuListener listener) {
        this.menuListener = listener;
    }

    /** Returns the Live Watch toggle menu item so callers can read/set its state. */
    public JCheckBoxMenuItem getLiveWatchToggle() {
        return liveWatchToggle;
    }

    /** Returns the Network Polling toggle menu item so callers can read/set its state. */
    public JCheckBoxMenuItem getNetPollToggle() {
        return netPollToggle;
    }

    /** Returns the Web Server toggle menu item so callers can read/set its state. */
    public JCheckBoxMenuItem getWebServerToggle() {
        return webServerToggle;
    }

    /** Returns the "Open Web Interface…" menu item so callers can enable/disable it. */
    public JMenuItem getOpenWebItem() {
        return openWebItem;
    }

    /** Returns the Show Score Column toggle so callers can read/set its state. */
    public JCheckBoxMenuItem getShowScoreToggle() {
        return showScoreToggle;
    }
}
