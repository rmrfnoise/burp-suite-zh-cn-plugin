package cn.burp.i18n;

import burp.api.montoya.MontoyaApi;

import javax.swing.AbstractButton;
import javax.swing.CellRendererPane;
import javax.swing.JComboBox;
import javax.swing.JComponent;
import javax.swing.JEditorPane;
import javax.swing.JLabel;
import javax.swing.JList;
import javax.swing.JTable;
import javax.swing.JTabbedPane;
import javax.swing.JToolTip;
import javax.swing.JTree;
import javax.swing.JWindow;
import javax.swing.ListCellRenderer;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import javax.swing.UIManager;
import javax.swing.border.Border;
import javax.swing.border.TitledBorder;
import javax.swing.event.ChangeEvent;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import javax.swing.event.ListSelectionEvent;
import javax.swing.event.TableColumnModelEvent;
import javax.swing.event.TableColumnModelListener;
import javax.swing.table.JTableHeader;
import javax.swing.table.TableCellRenderer;
import javax.swing.table.TableColumn;
import javax.swing.table.TableColumnModel;
import javax.swing.text.Document;
import javax.swing.text.JTextComponent;
import javax.swing.tree.TreeCellRenderer;

import java.awt.AWTEvent;
import java.awt.Component;
import java.awt.Container;
import java.awt.Dialog;
import java.awt.Font;
import java.awt.Frame;
import java.awt.GraphicsEnvironment;
import java.awt.Toolkit;
import java.awt.Window;
import java.awt.event.AWTEventListener;
import java.awt.event.ComponentEvent;
import java.awt.event.ContainerEvent;
import java.awt.event.MouseEvent;
import java.awt.event.WindowEvent;
import java.beans.PropertyChangeEvent;
import java.beans.PropertyChangeListener;
import java.io.IOException;
import java.io.InputStream;
import java.lang.ref.WeakReference;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 编排层：把 AWT 事件、定时器、组件树遍历、词库生命周期串起来。
 *
 * <ul>
 *   <li>新出现的界面靠容器/显示事件即时捕获；Burp 复用组件 {@code setText} 靠属性监听当场改回；</li>
 *   <li>节奏：属性监听（即时）→ 点击局部扫描（200ms）→ 热点复核（1s 轮转）→ 全树兜底（默认 300s）；</li>
 *   <li>反射深扫只对 Burp 自绘组件做，每秒限流；表格单元格只在绘制层翻译，不改 TableModel；</li>
 *   <li>磁盘 IO 全部在后台线程；任何异常都在本类内部吞掉 —— EDT 崩了等于 Burp 崩了。</li>
 * </ul>
 */
public final class Translator implements AWTEventListener {

    private static final int MAX_DEPTH = 80;
    private static final int HOT_LIMIT = 600;
    private static final int HOT_BATCH = 100;
    private static final long DEEP_MIN_GAP_MS = 60_000L;
    private static final int DEEP_PER_SECOND = 60;
    private static final long DEEP_EMPTY_RESCAN_MS = 10_000L;
    private static final int MAX_HTML_CHARS = 20_000;
    private static final int MAX_PLAIN_RICH_CHARS = 8_000;
    private static final String[] PLACEHOLDER_KEYS = {"JTextField.placeholderText", "promptText"};

    /** 当前活着的实例。Burp 里"移除再添加"时旧实例的定时器可能还在跑，新实例必须先掐死它。 */
    private static final AtomicReference<Translator> CURRENT = new AtomicReference<>();

    private final MontoyaApi api;
    private final Path home;
    private final TextTranslator engine = new TextTranslator();

    private volatile boolean alive;
    private final List<Timer> timers = new ArrayList<>();
    private final ExecutorService io = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "burp-suite-zh-cn-plugin-io");
        t.setDaemon(true);
        return t;
    });

    private Path dictPath;
    private volatile Dictionary dict = Dictionary.EMPTY;
    private volatile long dictStamp = -1L;
    private final AtomicBoolean dictionaryLoading = new AtomicBoolean();

    /** 已挂上的属性监听器。值里只持有组件弱引用，避免 map 的 value 把 key 钉死。 */
    private final Map<Component, PropertyWatcher> watchers = new WeakHashMap<>();
    /** 监听器与临时渲染器的卸载动作。 */
    private final Map<Object, Runnable> detachers = new WeakHashMap<>();
    private final List<WeakReference<TableColumn>> translatedColumns = new ArrayList<>();
    private final Set<Window> sweptPopups = newSet();

    private final List<WeakReference<Component>> hot = new ArrayList<>();
    private final Set<Component> hotSet = newSet();
    private final Map<Component, String> hotText = new WeakHashMap<>();
    private int hotCursor;

    private final Map<Component, Long> deepStamp = new WeakHashMap<>();
    private final Map<Component, Integer> deepRetry = new WeakHashMap<>();
    private long deepSecond;
    private int deepUsed;

    private boolean rewriting;
    private boolean richBusy;
    private int rewrites;
    private int deepRewrites;
    private boolean fontApplied;

    private Component pendingClick;
    private Timer clickTimer;
    private Timer resweepTimer;

    Translator(MontoyaApi api) {
        this.api = api;
        this.home = Paths.get(System.getProperty("user.home", "."), ".burp-i18n");
    }

    // ================================================================== 生命周期

    void start() {
        try {
            Translator previous = CURRENT.getAndSet(this);
            if (previous != null && previous != this) {
                previous.stop();
            }
            // Burp 每次 Add 都新建 ClassLoader，静态变量跨不过去，只能顺着 AWT 事件总线找旧实例
            killStaleInstances();
            alive = true;
            try {
                Files.createDirectories(home);
            } catch (Throwable t) {
                log("cannot create data directory: " + t);
            }
            try {
                dictPath = resolveDictionaryPath();
                loadDictionaryNow();
            } catch (Throwable t) {
                log("dictionary load failed, falling back to bundled: " + t);
                useBundledDictionary();
            }
            registerHook();
            applyFontIfNeeded();
            log("build " + buildVersion() + ", AWT listeners: " + countInstances()
                    + ", dictionary: " + dict.size() + " entries / " + dict.ruleCount()
                    + " rules <- " + (dictPath == null ? "<bundled>" : dictPath));
            logDictionaryProblems(dict);
            SwingUtilities.invokeLater(this::startTimers);
        } catch (Throwable t) {
            log("init failed: " + t);
            try {
                stop();
            } catch (Throwable ignored) {
                // 启动失败时尽力清理
            }
        }
    }

    /**
     * 彻底停机。声明为 {@code public} 是有意的：跨类加载器清理旧实例只能靠反射调用。
     */
    public void stop() {
        alive = false;
        CURRENT.compareAndSet(this, null);
        for (Timer timer : new ArrayList<>(timers)) {
            try {
                timer.stop();
            } catch (Throwable ignored) {
                // 单个失败不影响其它
            }
        }
        timers.clear();
        if (clickTimer != null) {
            clickTimer.stop();
            clickTimer = null;
        }
        try {
            Toolkit.getDefaultToolkit().removeAWTEventListener(this);
        } catch (Throwable ignored) {
            // 已摘掉或从未挂上
        }
        detachListenersSafely();
        io.shutdownNow();
        hot.clear();
        hotSet.clear();
        hotText.clear();
        deepStamp.clear();
        deepRetry.clear();
        sweptPopups.clear();
        dictionaryLoading.set(false);
        Reflect.clearCaches();
        dict = Dictionary.EMPTY;
        pendingClick = null;
    }

    // ================================================================== 词库

    private Path resolveDictionaryPath() throws IOException {
        String override = System.getProperty("burp.i18n.dict");
        if (override != null && !override.trim().isEmpty()) {
            Path custom = Paths.get(override.trim());
            if (Files.isReadable(custom)) {
                log("using dictionary from system property: " + custom);
                return custom;
            }
            log("burp.i18n.dict is not readable, using default path: " + custom);
        }
        Path target = home.resolve("dict.json");
        byte[] bundled = readBundledDictionary();
        if (!Files.exists(target)) {
            if (bundled != null) {
                Files.write(target, bundled);
                log("wrote bundled dictionary to " + target);
            }
            return target;
        }
        if (bundled != null) {
            upgradeDictionaryIfNewer(target, bundled);
        }
        return target;
    }

    private static byte[] readBundledDictionary() {
        try (InputStream in = Translator.class.getResourceAsStream("/dict.json")) {
            return in == null ? null : in.readAllBytes();
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /** 内置词库版本更高时自动升级磁盘副本，旧文件留备份。 */
    private void upgradeDictionaryIfNewer(Path target, byte[] bundled) {
        try {
            int bundledVersion = Dictionary.parseVersion(new String(bundled, StandardCharsets.UTF_8));
            int diskVersion = Dictionary.parseVersion(Files.readString(target, StandardCharsets.UTF_8));
            if (bundledVersion <= diskVersion) {
                return;
            }
            Path backup = home.resolve("dict.json.bak-" + LocalDateTime.now()
                    .format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS")));
            Files.copy(target, backup, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            // 先写临时文件再原子替换，避免写到一半崩溃留下半截词库
            Path temp = home.resolve("dict.json.tmp");
            Files.write(temp, bundled);
            try {
                Files.move(temp, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                        java.nio.file.StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException atomicUnsupported) {
                Files.move(temp, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
            log("dictionary upgraded v" + diskVersion + " -> v" + bundledVersion
                    + ", backup: " + backup.getFileName());
        } catch (Throwable t) {
            log("dictionary upgrade skipped: " + t.getMessage());
        }
    }

    private void loadDictionaryNow() throws IOException {
        if (dictPath == null) {
            return;
        }
        Dictionary loaded = Dictionary.load(dictPath);
        if (loaded.isEmpty()) {
            log("dictionary is empty, UI stays English: " + dictPath);
            return;
        }
        dict = loaded;
        dictStamp = Files.getLastModifiedTime(dictPath).toMillis();
    }

    private void useBundledDictionary() {
        byte[] bundled = readBundledDictionary();
        if (bundled == null) {
            return;
        }
        try {
            Dictionary loaded = Dictionary.fromJson(new String(bundled, StandardCharsets.UTF_8));
            if (!loaded.isEmpty()) {
                dict = loaded;
                dictStamp = -1L;
                log("using bundled dictionary in memory: " + loaded.size() + " entries");
            }
        } catch (Throwable t) {
            log("bundled dictionary is broken: " + t);
        }
    }

    /** 热重载：文件读取与解析都在后台线程，解析好后回 EDT 换快照并重扫。 */
    private void reloadDictionaryIfChanged() {
        if (!alive || dictPath == null || !dictionaryLoading.compareAndSet(false, true)) {
            return;
        }
        io.execute(() -> {
            long stamp = -1L;
            try {
                stamp = Files.getLastModifiedTime(dictPath).toMillis();
                if (stamp == dictStamp) {
                    return;
                }
                Dictionary loaded = Dictionary.load(dictPath);
                if (loaded.isEmpty()) {
                    log("dictionary is empty, keeping current: " + dictPath);
                    dictStamp = stamp;
                    return;
                }
                long applied = stamp;
                SwingUtilities.invokeLater(() -> applyDictionary(loaded, applied));
            } catch (Throwable t) {
                // 记住坏文件的 mtime，避免每 8 秒重试同一个文件；用户改好后 mtime 会变
                if (stamp > 0) {
                    dictStamp = stamp;
                }
                log("dictionary reload failed, keeping current: " + t.getMessage());
            } finally {
                dictionaryLoading.set(false);
            }
        });
    }

    private void applyDictionary(Dictionary loaded, long stamp) {
        if (!alive) {
            return;
        }
        Dictionary previous = dict;
        dict = loaded;
        dictStamp = stamp;
        if (loaded.applyFont && !fontApplied) {
            applyFont(loaded);
            fontApplied = true;
        }
        log("dictionary reloaded: " + loaded.size() + " entries / " + loaded.ruleCount() + " rules");
        logDictionaryProblems(loaded);
        if (previous.resweepSeconds != loaded.resweepSeconds) {
            restartResweepTimer();
        }
        // 之前因"没词条"而停下的组件要重新过一遍
        hotText.clear();
        deepStamp.clear();
        deepRetry.clear();
        sweepAll("reload");
    }

    private void logDictionaryProblems(Dictionary loaded) {
        for (String problem : loaded.problems) {
            log("dictionary warning: " + problem);
        }
    }

    // ================================================================== 定时器

    private void startTimers() {
        if (!alive) {
            return;
        }
        once(1500, () -> sweepAll("initial"));
        once(8000, () -> sweepAll("late"));
        every(8000, this::reloadDictionaryIfChanged);
        every(1000, this::retranslateHot);
        every(500, this::translateOpenMenus);
        startResweepTimer();
    }

    private void restartResweepTimer() {
        if (resweepTimer != null) {
            resweepTimer.stop();
            timers.remove(resweepTimer);
            resweepTimer = null;
        }
        startResweepTimer();
    }

    private void startResweepTimer() {
        int seconds = dict.resweepSeconds;
        if (seconds <= 0) {
            return;
        }
        resweepTimer = new Timer(seconds * 1000, e -> guard(() -> sweepAll("resweep")));
        resweepTimer.setRepeats(true);
        timers.add(resweepTimer);
        resweepTimer.start();
    }

    private void once(int delayMs, Runnable task) {
        if (!alive) {
            return;
        }
        Timer timer = new Timer(delayMs, null);
        timer.setRepeats(false);
        timer.addActionListener(e -> {
            timers.remove(timer);
            timer.stop();
            guard(task);
        });
        timers.add(timer);
        timer.start();
    }

    private void every(int delayMs, Runnable task) {
        if (!alive) {
            return;
        }
        Timer timer = new Timer(delayMs, e -> guard(task));
        timer.setRepeats(true);
        timers.add(timer);
        timer.start();
    }

    private void guard(Runnable task) {
        if (!alive) {
            return;
        }
        try {
            task.run();
        } catch (Throwable ignored) {
            // 单个任务失败不影响后续轮次
        }
    }

    // ================================================================== AWT 钩子

    private void registerHook() {
        long mask = AWTEvent.COMPONENT_EVENT_MASK | AWTEvent.CONTAINER_EVENT_MASK
                | AWTEvent.WINDOW_EVENT_MASK | AWTEvent.MOUSE_EVENT_MASK;
        Toolkit.getDefaultToolkit().addAWTEventListener(this, mask);
        try {
            api.extension().registerUnloadingHandler(() -> {
                try {
                    stop();
                } catch (Throwable ignored) {
                    // 卸载阶段忽略一切异常
                }
            });
        } catch (Throwable t) {
            log("register unload hook failed: " + t);
        }
    }

    @Override
    public void eventDispatched(AWTEvent event) {
        if (!alive || dict.isEmpty()) {
            return;
        }
        try {
            int id = event.getID();
            if (event instanceof ContainerEvent containerEvent) {
                if (id == ContainerEvent.COMPONENT_ADDED) {
                    // getComponent() 是容器本身，新增的是 getChild()
                    translateTree(containerEvent.getChild(), 0, false);
                }
            } else if (event instanceof WindowEvent windowEvent) {
                if (id == WindowEvent.WINDOW_OPENED) {
                    Window window = windowEvent.getWindow();
                    translateTree(window, 0, false);
                    // 对话框先显示、后填内容，当场扫必然扫到空
                    scheduleWindowRescan(window, 900);
                    scheduleWindowRescan(window, 2600);
                }
            } else if (event instanceof MouseEvent mouseEvent) {
                // MouseEvent 也是 ComponentEvent，必须排在前面判断
                if (id == MouseEvent.MOUSE_RELEASED) {
                    // 自绘卡片点击后原地重绘，没有 setText，属性监听抓不到
                    queueClickSweep(mouseEvent.getComponent());
                }
            } else if (event instanceof ComponentEvent componentEvent) {
                if (id == ComponentEvent.COMPONENT_SHOWN) {
                    // 已打开过的设置窗口再次显示时不会再收到 WINDOW_OPENED。
                    if (componentEvent.getComponent() instanceof Window window) {
                        translateTree(window, 0, false);
                    } else {
                        translateComponent(componentEvent.getComponent(), false);
                    }
                }
            }
        } catch (Throwable ignored) {
            // 绝不让异常冒泡到 EDT
        }
    }

    private void queueClickSweep(Component c) {
        if (c == null) {
            return;
        }
        pendingClick = c;
        if (clickTimer == null) {
            clickTimer = new Timer(200, e -> {
                Component target = pendingClick;
                pendingClick = null;
                if (alive && target != null) {
                    sweepAround(target);
                }
            });
            clickTimer.setRepeats(false);
        }
        clickTimer.restart();
    }

    /** 只扫点击处及其兄弟/父级；大范围重建由容器事件负责。 */
    private void sweepAround(Component c) {
        if (!alive || dict.isEmpty()) {
            return;
        }
        try {
            if (!SwingUtilities.isEventDispatchThread()) {
                SwingUtilities.invokeLater(() -> sweepAround(c));
                return;
            }
            translateComponent(c, false);
            Container parent = c.getParent();
            if (parent != null) {
                for (Component sibling : parent.getComponents()) {
                    if (sibling != c) {
                        translateComponent(sibling, false);
                    }
                }
                translateComponent(parent, false);
            }
        } catch (Throwable ignored) {
            // 绝不让异常冒泡
        }
    }

    /** 弹出菜单既不在主窗口组件树里，打开时也不触发 WINDOW_OPENED，只能轮询。 */
    private void translateOpenMenus() {
        if (!alive || dict.isEmpty()) {
            return;
        }
        boolean anyPopup = false;
        try {
            javax.swing.MenuElement[] path = javax.swing.MenuSelectionManager.defaultManager().getSelectedPath();
            if (path != null && path.length > 0) {
                anyPopup = true;
                for (javax.swing.MenuElement element : path) {
                    if (element == null || element.getComponent() == null) {
                        continue;
                    }
                    Component c = element.getComponent();
                    translateComponent(c, false);
                    // 同一层的兄弟项不会被选中，必须跟着扫一遍
                    if (c instanceof Container container) {
                        for (Component child : container.getComponents()) {
                            translateComponent(child, false);
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
            // 菜单层异常不影响主体翻译
        }
        try {
            for (Window w : Window.getWindows()) {
                if (w == null || !w.isVisible() || w instanceof Frame || w instanceof Dialog) {
                    continue; // 主窗口和对话框由常规扫描负责
                }
                boolean popup = w instanceof JWindow
                        || w.getClass().getName().toLowerCase(Locale.ROOT).contains("popup");
                if (!popup) {
                    continue;
                }
                anyPopup = true;
                if (sweptPopups.add(w)) {
                    translateTree(w, 0, false);
                }
            }
        } catch (Throwable ignored) {
            // 同上
        }
        if (!anyPopup) {
            sweptPopups.clear(); // 弹层都关了，下次重新扫
        }
    }

    // ================================================================== 扫描

    private void sweepAll(String reason) {
        if (!alive || dict.isEmpty()) {
            return;
        }
        long startedAt = System.nanoTime();
        for (Window w : Window.getWindows()) {
            if (w == null || !w.isShowing()) {
                continue;
            }
            try {
                translateTree(w, 0, false);
            } catch (Throwable ignored) {
                // 单个窗口失败不影响其它窗口
            }
        }
        log("sweep(" + reason + ") " + (System.nanoTime() - startedAt) / 1_000_000 + "ms: "
                + rewrites + " rewritten / " + deepRewrites + " deep");
    }

    private void translateTree(Component root, int depth, boolean forceDeep) {
        if (root == null || depth > MAX_DEPTH || !alive || dict.isEmpty()
                || root instanceof CellRendererPane) {
            return;
        }
        if (!SwingUtilities.isEventDispatchThread()) {
            SwingUtilities.invokeLater(() -> {
                try {
                    translateTree(root, depth, forceDeep);
                } catch (Throwable ignored) {
                    // 绝不让异常冒泡到 EDT
                }
            });
            return;
        }
        try {
            translateComponent(root, forceDeep);
        } catch (Throwable ignored) {
            // 单个组件失败不能中断整窗扫描
        }
        if (root instanceof Container container) {
            for (Component child : container.getComponents()) {
                try {
                    translateTree(child, depth + 1, forceDeep);
                } catch (Throwable ignored) {
                    // 坏掉一个子树，其它子树照常
                }
            }
        }
    }

    /** 整个方法在 {@code rewriting} 保护下执行：挡住我们自己 setText 触发的递归事件。 */
    private void translateComponent(Component c, boolean forceDeep) {
        boolean previous = rewriting;
        rewriting = true;
        try {
            translateInner(c, forceDeep);
        } catch (Throwable ignored) {
            // 单个组件失败不影响其它组件
        } finally {
            rewriting = previous;
        }
    }

    private void translateInner(Component c, boolean forceDeep) {
        if (!alive || dict.isEmpty() || c == null
                || c.getClass().getName().startsWith("cn.burp.i18n")) {
            return;
        }
        // 表格/列表/树的单元格渲染器是临时组件，里面的文字是用户数据
        if (c.getParent() instanceof CellRendererPane) {
            return;
        }
        if (c instanceof JTextComponent text) {
            if (text instanceof JEditorPane) {
                translateRichText(text);
                installWatcher(c);
                translateTooltip(text);
                translateBorderTitle(text);
            } else {
                translatePlainText(text);
                translateTooltip(text);
                installWatcher(c);
                translateBorderTitle(text);
            }
            return;
        }
        // 只要被扫到一次就挂监听，之后 Burp 再怎么 setText 都能当场接住
        installWatcher(c);
        if (c instanceof AbstractButton button) {
            applyText(button, button.getText());
        } else if (c instanceof JLabel label) {
            applyText(label, label.getText());
        } else if (c instanceof JToolTip tip) {
            TextTranslator.Result result = engine.translate(dict, tip.getTipText());
            if (result.changed()) {
                tip.setTipText(result.text());
                rewrites++;
            }
        } else if (c instanceof JTabbedPane tabs) {
            retitleTabs(tabs);
        } else if (c instanceof JTable table) {
            translateTableHeader(table);
            installCellRenderers(table);
        } else if (dict.translateCells && Reflect.isBurpComponent(c) && c instanceof JComboBox<?> box) {
            installComboRenderer(box);
        } else if (dict.translateCells && Reflect.isBurpComponent(c) && c instanceof JTree tree) {
            installTreeRenderer(tree);
        } else if (dict.translateCells && Reflect.isBurpComponent(c) && c instanceof JList<?> list) {
            installNavigationRenderer(list);
        } else if (c instanceof Window window) {
            translateWindowTitle(window);
        } else if (Reflect.isCustom(c)) {
            String text = Reflect.quickText(c);
            if (text != null && text.length() <= MAX_PLAIN_RICH_CHARS) {
                applyText(c, text);
            }
        }
        if (c instanceof JComponent component) {
            translateTooltip(component);
            translateBorderTitle(component);
        }
        if (dict.deepScan && Reflect.isBurpComponent(c) && deepDue(c, forceDeep)) {
            deepScanComponent(c);
        }
    }

    private void translateTooltip(JComponent component) {
        String before = component.getToolTipText();
        if (before == null || before.isEmpty()) {
            return;
        }
        TextTranslator.Result result = engine.translate(dict, before);
        if (result.changed()) {
            component.setToolTipText(result.text());
        }
    }

    /** 只读文本框整串命中才动；可编辑框的内容不碰，但灰色占位文字要翻。 */
    private void translatePlainText(JTextComponent component) {
        if (component.isEditable()) {
            translatePlaceholder(component);
            return;
        }
        Document document = component.getDocument();
        // 先用文档长度挡住大文本：getText() 会把整个文档复制出来
        if (document == null || document.getLength() > MAX_PLAIN_RICH_CHARS) {
            translatePlaceholder(component);
            return;
        }
        String before = component.getText();
        if (before != null && !before.isEmpty()) {
            TextTranslator.Result result = engine.translate(dict, before);
            if (result.changed()) {
                component.setText(result.text());
                rewrites++;
                if (result.dynamic()) {
                    markHot(component);
                }
            }
        }
        translatePlaceholder(component);
    }

    private void retitleTabs(JTabbedPane tabs) {
        // setTitleAt 会同步触发 indexForTitle；用 rewriting 挡住嵌套的整套重翻
        boolean previous = rewriting;
        rewriting = true;
        try {
            boolean changed = false;
            for (int i = 0; i < tabs.getTabCount(); i++) {
                String before = tabs.getTitleAt(i);
                TextTranslator.Result result = engine.translate(dict, before);
                if (result.changed()) {
                    tabs.setTitleAt(i, result.text());
                    rewrites++;
                    changed = true;
                    if (result.dynamic()) {
                        markHot(tabs);
                    }
                }
                String tip = tabs.getToolTipTextAt(i);
                if (tip != null) {
                    TextTranslator.Result tipResult = engine.translate(dict, tip);
                    if (tipResult.changed()) {
                        tabs.setToolTipTextAt(i, tipResult.text());
                    }
                }
            }
            if (changed) {
                tabs.repaint();
            }
        } finally {
            rewriting = previous;
        }
    }

    private void translateTableHeader(JTable table) {
        JTableHeader header = table.getTableHeader();
        if (header == null || header.getColumnModel() == null) {
            return;
        }
        TableColumnModel columns = header.getColumnModel();
        boolean changed = false;
        for (int i = 0; i < columns.getColumnCount(); i++) {
            if (!(columns.getColumn(i).getHeaderValue() instanceof String text)) {
                continue;
            }
            TextTranslator.Result result = engine.translate(dict, text);
            if (result.changed()) {
                columns.getColumn(i).setHeaderValue(result.text());
                rewrites++;
                changed = true;
            }
        }
        if (changed) {
            header.repaint();
        }
    }

    // 只在绘制时替换标签，不改变原有图标、选择状态和数据模型。
    private Component renderLabel(Component cell) {
        if (alive && dict.translateCells && cell instanceof JLabel label) {
            String text = label.getText();
            if (text != null && text.length() <= 200) {
                String hit = dict.lookup(text);
                if (hit != null) {
                    label.setText(hit);
                }
            }
        }
        return cell;
    }

    private <T> void installComboRenderer(JComboBox<T> box) {
        ListCellRenderer<? super T> original = box.getRenderer();
        if (original == null || box.isEditable() || detachers.containsKey(box)) {
            return;
        }
        ListCellRenderer<T> wrapper = (list, value, index, selected, focus) ->
                renderLabel(original.getListCellRendererComponent(list, value, index, selected, focus));
        WeakReference<JComboBox<T>> ref = new WeakReference<>(box);
        detachers.put(box, () -> {
            JComboBox<T> target = ref.get();
            if (target != null && target.getRenderer() == wrapper) {
                target.setRenderer(original);
            }
        });
        box.setRenderer(wrapper);
    }

    private void installTreeRenderer(JTree tree) {
        TreeCellRenderer original = tree.getCellRenderer();
        if (original == null || detachers.containsKey(tree)) {
            return;
        }
        Window window = SwingUtilities.getWindowAncestor(tree);
        String title = window instanceof Dialog dialog ? dialog.getTitle()
                : window instanceof Frame frame ? frame.getTitle() : null;
        boolean settings = "Settings".equals(title) || (title != null && title.equals(dict.lookup("Settings")));
        if (!settings) {
            return;
        }
        TreeCellRenderer wrapper = (target, value, selected, expanded, leaf, row, focus) ->
                renderLabel(original.getTreeCellRendererComponent(
                        target, value, selected, expanded, leaf, row, focus));
        WeakReference<JTree> ref = new WeakReference<>(tree);
        detachers.put(tree, () -> {
            JTree target = ref.get();
            if (target != null && target.getCellRenderer() == wrapper) {
                target.setCellRenderer(original);
            }
        });
        tree.setCellRenderer(wrapper);
    }

    private <T> void installNavigationRenderer(JList<T> list) {
        ListCellRenderer<? super T> original = list.getCellRenderer();
        if (original == null || detachers.containsKey(list)) {
            return;
        }
        ListCellRenderer<T> wrapper = (target, value, index, selected, focus) -> {
            Component cell = original.getListCellRendererComponent(target, value, index, selected, focus);
            // 整理器首行与设置窗口底部均为固定入口，其余行可能是用户的集合名。
            if (alive && dict.translateCells && index == 0 && cell instanceof JLabel label) {
                String text = label.getText();
                if ("Configuration library".equals(text)) {
                    return renderLabel(label);
                }
                if (text != null && text.startsWith("<html>Inbox<b>")) {
                    String hit = dict.lookup("Inbox");
                    if (hit != null) {
                        label.setText("<html>" + HtmlText.escape(hit) + text.substring("<html>Inbox".length()));
                    }
                }
            }
            return cell;
        };
        WeakReference<JList<T>> ref = new WeakReference<>(list);
        detachers.put(list, () -> {
            JList<T> target = ref.get();
            if (target != null && target.getCellRenderer() == wrapper) {
                target.setCellRenderer(original);
            }
        });
        list.setCellRenderer(wrapper);
    }

    /** 给表格每列套一层"绘制时翻译"的渲染器，绝不改写 TableModel 里的数据。 */
    private void installCellRenderers(JTable table) {
        if (!dict.translateCells) {
            return;
        }
        TableColumnModel columns = table.getColumnModel();
        if (columns == null) {
            return;
        }
        boolean installed = false;
        for (int i = 0; i < columns.getColumnCount(); i++) {
            try {
                TableColumn column = columns.getColumn(i);
                TableCellRenderer current = column.getCellRenderer();
                if (current instanceof TranslatingCellRenderer wrapper) {
                    if (wrapper.owner() == this) {
                        continue; // 已经是当前实例装的，别重复套
                    }
                    current = wrapper.original(); // 旧实例的包装，拆掉重装
                }
                boolean inherited = current == null;
                if (inherited) {
                    current = table.getDefaultRenderer(table.getColumnClass(i));
                }
                if (current instanceof TranslatingCellRenderer other) {
                    current = other.delegate;
                }
                if (current == null) {
                    continue;
                }
                column.setCellRenderer(new TranslatingCellRenderer(this, current, inherited));
                translatedColumns.add(new WeakReference<>(column));
                installed = true;
            } catch (Throwable ignored) {
                // 单列出问题不影响其它列
            }
        }
        if (installed) {
            table.repaint();
        }
    }

    /**
     * 单元格渲染器包装：绘制前把显示文本换成译文；只做精确词条匹配（单元格里可能是用户数据）。
     * 只持有 Translator 弱引用，避免表格把旧 ClassLoader 钉死。
     */
    private static final class TranslatingCellRenderer implements TableCellRenderer {

        private final WeakReference<Translator> owner;
        private final TableCellRenderer delegate;

        private final boolean inherited;

        TranslatingCellRenderer(Translator owner, TableCellRenderer delegate, boolean inherited) {
            this.inherited = inherited;
            this.owner = new WeakReference<>(owner);
            this.delegate = delegate;
        }

        Translator owner() {
            return owner.get();
        }

        // 原本跟随表格默认渲染器的列在卸载时应恢复为 null。
        TableCellRenderer original() {
            return inherited ? null : delegate;
        }

        @Override
        public Component getTableCellRendererComponent(JTable table, Object value, boolean isSelected,
                boolean hasFocus, int row, int column) {
            Component c = delegate.getTableCellRendererComponent(
                    table, value, isSelected, hasFocus, row, column);
            Translator translator = owner.get();
            if (c == null || translator == null || !translator.alive || !translator.dict.translateCells) {
                return c;
            }
            // 快捷键、系统影响等列用对象作值，真正的文案由原渲染器产生。
            String name = table.getColumnName(column);
            if ("Action".equals(name) || "System impact".equals(name) || "Operator".equals(name)
                    || "Certificate".equals(name) || "Category".equals(name)
                    || "Per-host".equals(value) && name != null && name.equals(translator.dict.lookup("Certificate"))) {
                return translator.renderLabel(c);
            }
            if (!(value instanceof String text) || !isTranslatableCell(text) || HtmlText.containsCjk(text)) {
                return c;
            }
            String hit = translator.dict.lookup(text);
            if (hit == null || hit.equals(text)) {
                return c;
            }
            if (c instanceof JLabel label) {
                label.setText(hit);
            } else if (c instanceof AbstractButton button) {
                button.setText(hit);
            } else if (c instanceof JTextComponent textComponent) {
                textComponent.setText(hit);
            }
            return c;
        }
    }

    /** 单元格候选：短语，或"首字母大写的纯字母单词"。 */
    private static boolean isTranslatableCell(String s) {
        if (s.length() < 4 || s.length() > 200) {
            return false;
        }
        if (s.indexOf(' ') > 0) {
            return true;
        }
        if (!Character.isUpperCase(s.charAt(0))) {
            return false;
        }
        for (int i = 1; i < s.length(); i++) {
            if (!Character.isLetter(s.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    private void translateWindowTitle(Window window) {
        String title;
        if (window instanceof Frame frame) {
            title = frame.getTitle();
        } else if (window instanceof Dialog dialog) {
            title = dialog.getTitle();
        } else {
            return;
        }
        if (title == null || title.isEmpty()) {
            return;
        }
        TextTranslator.Result result = engine.translate(dict, title);
        if (!result.changed()) {
            return;
        }
        try {
            if (window instanceof Frame frame) {
                frame.setTitle(result.text());
            } else if (window instanceof Dialog dialog) {
                dialog.setTitle(result.text());
            }
            rewrites++;
        } catch (Throwable ignored) {
            // 某些窗口不允许改标题
        }
    }

    private void translateBorderTitle(JComponent component) {
        Border border = component.getBorder();
        if (!(border instanceof TitledBorder titled)) {
            return;
        }
        String before = titled.getTitle();
        if (before == null || before.isEmpty()) {
            return;
        }
        TextTranslator.Result result = engine.translate(dict, before);
        if (!result.changed()) {
            return;
        }
        titled.setTitle(result.text());
        component.revalidate();
        component.repaint();
    }

    private void translatePlaceholder(JTextComponent component) {
        if (dict.deepScan && component instanceof javax.swing.JTextField && Reflect.isBurpComponent(component)) {
            Reflect.translateSearchHint(component, dict.lookup("Search"));
        }
        JComponent jc = (JComponent) component;
        for (String key : PLACEHOLDER_KEYS) {
            try {
                if (jc.getClientProperty(key) instanceof String original) {
                    TextTranslator.Result result = engine.translate(dict, original);
                    if (result.changed()) {
                        jc.putClientProperty(key, result.text());
                    }
                }
            } catch (Throwable ignored) {
                // 个别组件不接受该属性
            }
        }
    }

    // ================================================================== 富文本

    private void translateRichText(JTextComponent component) {
        if (!alive || richBusy) {
            return;
        }
        richBusy = true;
        try {
            // setText 可能换掉 Document，监听器会失效；每次进来先确保已挂上
            watchDocument(component);
            if (component instanceof JEditorPane editor
                    && "text/html".equalsIgnoreCase(editor.getContentType())) {
                translateHtml(editor);
                return;
            }
            if (component.isEditable()) {
                return;
            }
            Document document = component.getDocument();
            if (document == null || document.getLength() > MAX_PLAIN_RICH_CHARS) {
                return;
            }
            String text = component.getText();
            if (text == null || text.isEmpty() || text.length() > MAX_PLAIN_RICH_CHARS) {
                return;
            }
            TextTranslator.Result result = engine.translate(dict, text);
            if (result.changed()) {
                component.setText(result.text());
                rewrites++;
            }
        } catch (Throwable ignored) {
            // 富文本结构千变万化，任何异常都只放弃这一个组件
        } finally {
            richBusy = false;
        }
    }

    private void translateHtml(JEditorPane editor) {
        if (!dict.translateHtml || editor.isEditable()) {
            return; // 可编辑 HTML 面板里是用户内容
        }
        // 先用 Document 长度（O(1)）挡掉大文档，再按源码长度判一次
        Document document = editor.getDocument();
        if (document == null || document.getLength() > MAX_HTML_CHARS) {
            return;
        }
        // base URL 指向外部主机时，这几乎肯定是用户请求回来的网页（Render 视图）
        if (isExternalPage(editor)) {
            return;
        }
        String source = editor.getText();
        if (source == null || source.isEmpty() || source.length() > MAX_HTML_CHARS) {
            return;
        }
        // 疑似用户网页时只做"整段压平后整串命中"
        String converted = TextTranslator.looksLikeWebPage(source)
                ? engine.htmlFlat(dict, source)
                : engine.html(dict, source);
        if (converted != null && !converted.equals(source)) {
            editor.setText(converted);
            editor.repaint();
            rewrites++;
        }
    }

    /** base URL 是否指向"用户请求回来的外部网站"。 */
    private static boolean isExternalPage(JEditorPane editor) {
        try {
            if (isExternalUrl(editor.getPage())) {
                return true;
            }
            return editor.getDocument() instanceof javax.swing.text.html.HTMLDocument html
                    && isExternalUrl(html.getBase());
        } catch (Throwable ignored) {
            // 拿不到 base 就按原来的启发式处理
        }
        return false;
    }

    private static boolean isExternalUrl(URL url) {
        if (url == null) {
            return false;
        }
        String protocol = url.getProtocol();
        if (!"http".equalsIgnoreCase(protocol) && !"https".equalsIgnoreCase(protocol)) {
            return false;
        }
        String host = url.getHost();
        if (host == null || host.isEmpty()) {
            return false;
        }
        host = host.toLowerCase(Locale.ROOT);
        // 只放行 PortSwigger 自己的文档站；localhost / 内网目标同样算用户页面
        return !(host.equals("portswigger.net") || host.endsWith(".portswigger.net"));
    }

    // ================================================================== 监听器

    /**
     * 给组件挂属性监听。只给"我们真的会改写"的属性挂监听，给表格、面板挂上等于白耗事件。
     */
    private void installWatcher(Component c) {
        if (c == null || !SwingUtilities.isEventDispatchThread() || watchers.containsKey(c)) {
            return;
        }
        if (!(c instanceof JComponent) && !(c instanceof Window)) {
            return;
        }
        if (c instanceof Window window) {
            PropertyWatcher watcher = new PropertyWatcher(c);
            watchers.put(c, watcher);
            attach(window, "title", watcher);
            return;
        }
        JComponent jc = (JComponent) c;
        boolean textCapable = c instanceof AbstractButton || c instanceof JLabel
                || c instanceof JToolTip || c instanceof JTabbedPane || c instanceof JTable
                || c instanceof JTextComponent || Reflect.isCustom(c);
        boolean titledBorder = jc.getBorder() instanceof TitledBorder;
        boolean hasTooltip = jc.getToolTipText() != null;
        // 普通面板（JPanel/JScrollPane…）不挂监听，否则几千个面板白占内存和事件
        if (!textCapable && !titledBorder && !hasTooltip) {
            return;
        }
        PropertyWatcher watcher = new PropertyWatcher(c);
        watchers.put(c, watcher);
        if (textCapable) {
            if (c instanceof AbstractButton || c instanceof JLabel || Reflect.isCustom(c)) {
                attach(jc, "text", watcher);
            }
            if (c instanceof JToolTip) {
                attach(jc, "tiptext", watcher); // JToolTip.setTipText 发的属性名是小写
            }
            if (c instanceof JTabbedPane) {
                attach(jc, "indexForTitle", watcher); // setTitleAt 触发 indexForTitle
            }
            if (c instanceof JTable table) {
                attach(jc, "model", watcher);
                watchColumns(table);
            }
            if (c instanceof JEditorPane) {
                attach(jc, "document", watcher);
                watchDocument((JTextComponent) c);
            } else if (c instanceof JTextComponent text && !text.isEditable()) {
                // 可编辑框不挂 DocumentListener，否则用户每敲一个键都会触发一轮翻译
                attach(jc, "document", watcher);
                watchDocument(text);
            }
        }
        if (textCapable || hasTooltip) {
            attach(jc, "toolTipText", watcher);
        }
        if (textCapable || titledBorder) {
            attach(jc, "border", watcher);
        }
    }

    private void attach(Component component, String property, PropertyWatcher watcher) {
        component.addPropertyChangeListener(property, watcher);
        watcher.names.add(property);
    }

    /** 必须留实例：removePropertyChangeListener 要传同一个对象才能摘掉。 */
    private final class PropertyWatcher implements PropertyChangeListener {

        private final WeakReference<Component> target;
        private final List<String> names = new ArrayList<>(4);

        PropertyWatcher(Component target) {
            this.target = new WeakReference<>(target);
        }

        @Override
        public void propertyChange(PropertyChangeEvent event) {
            Component c = target.get();
            if (c != null) {
                onProperty(c, event);
            }
        }
    }

    private void onProperty(Component c, PropertyChangeEvent event) {
        if (!alive || rewriting || dict.isEmpty()) {
            return; // 已卸载，或这次改动是我们自己刚写下去的
        }
        if (!SwingUtilities.isEventDispatchThread()) {
            SwingUtilities.invokeLater(() -> onProperty(c, event));
            return;
        }
        try {
            rewriting = true;
            switch (event.getPropertyName()) {
                case "text" -> {
                    if (event.getNewValue() instanceof String value) {
                        applyText(c, value);
                    }
                }
                case "toolTipText" -> {
                    if (event.getNewValue() instanceof String value && c instanceof JComponent jc) {
                        TextTranslator.Result result = engine.translate(dict, value);
                        if (result.changed()) {
                            jc.setToolTipText(result.text());
                        }
                    }
                }
                case "tiptext" -> {
                    if (c instanceof JToolTip tip && event.getNewValue() instanceof String value) {
                        TextTranslator.Result result = engine.translate(dict, value);
                        if (result.changed()) {
                            tip.setTipText(result.text());
                        }
                    }
                }
                case "indexForTitle" -> {
                    if (c instanceof JTabbedPane tabs) {
                        retitleTabs(tabs);
                    }
                }
                case "border" -> {
                    if (c instanceof JComponent jc) {
                        translateBorderTitle(jc);
                    }
                }
                case "title" -> {
                    if (c instanceof Window window) {
                        translateWindowTitle(window);
                    }
                }
                case "model" -> {
                    if (c instanceof JTable table) {
                        watchColumns(table);
                        installCellRenderers(table);
                        translateTableHeader(table);
                    }
                }
                case "document" -> {
                    if (c instanceof JTextComponent text) {
                        watchDocument(text);
                        // 此刻 rewriting 还是 true，推到本轮事件末尾再翻
                        SwingUtilities.invokeLater(() -> {
                            if (alive && !richBusy && text.isShowing()) {
                                translateRichText(text);
                            }
                        });
                    }
                }
                default -> {
                    // 其它属性不关心
                }
            }
        } catch (Throwable ignored) {
            // 绝不让异常冒泡到 EDT
        } finally {
            rewriting = false;
        }
    }

    private void applyText(Component c, String text) {
        if (text == null || text.isEmpty()) {
            return;
        }
        TextTranslator.Result result = engine.translate(dict, text);
        if (!result.changed()) {
            return;
        }
        if (c instanceof AbstractButton button) {
            button.setText(result.text());
        } else if (c instanceof JLabel label) {
            label.setText(result.text());
        } else if (Reflect.isCustom(c)) {
            Reflect.setText(c, result.text());
        } else {
            return;
        }
        rewrites++;
        if (result.dynamic()) {
            markHot(c);
        }
    }

    private void watchColumns(JTable table) {
        JTableHeader header = table.getTableHeader();
        if (header == null) {
            return;
        }
        TableColumnModel columns = header.getColumnModel();
        if (columns == null || detachers.containsKey(columns)) {
            return;
        }
        WeakReference<JTable> tableRef = new WeakReference<>(table);
        TableColumnModelListener listener = new TableColumnModelListener() {
            @Override
            public void columnAdded(TableColumnModelEvent e) {
                JTable target = tableRef.get();
                if (target != null) {
                    SwingUtilities.invokeLater(() -> {
                        if (alive) {
                            translateTableHeader(target);
                            installCellRenderers(target);
                        }
                    });
                }
            }

            @Override
            public void columnRemoved(TableColumnModelEvent e) {
            }

            @Override
            public void columnMoved(TableColumnModelEvent e) {
            }

            @Override
            public void columnMarginChanged(ChangeEvent e) {
            }

            @Override
            public void columnSelectionChanged(ListSelectionEvent e) {
            }
        };
        columns.addColumnModelListener(listener);
        WeakReference<TableColumnModel> columnsRef = new WeakReference<>(columns);
        detachers.put(columns, () -> {
            TableColumnModel c = columnsRef.get();
            if (c != null) {
                c.removeColumnModelListener(listener);
            }
        });
    }

    private void watchDocument(JTextComponent component) {
        Document document;
        try {
            document = component.getDocument();
        } catch (Throwable t) {
            return;
        }
        if (document == null || detachers.containsKey(document)) {
            return;
        }
        WeakReference<JTextComponent> componentRef = new WeakReference<>(component);
        DocumentListener listener = new DocumentListener() {
            @Override
            public void insertUpdate(DocumentEvent e) {
                scheduleRichRetranslate(componentRef);
            }

            @Override
            public void removeUpdate(DocumentEvent e) {
                // 我们自己的改写也会走这里，不重复触发
            }

            @Override
            public void changedUpdate(DocumentEvent e) {
                scheduleRichRetranslate(componentRef);
            }
        };
        document.addDocumentListener(listener);
        WeakReference<Document> documentRef = new WeakReference<>(document);
        detachers.put(document, () -> {
            Document d = documentRef.get();
            if (d != null) {
                d.removeDocumentListener(listener);
            }
        });
    }

    private void scheduleRichRetranslate(WeakReference<JTextComponent> ref) {
        if (!alive || rewriting || richBusy) {
            return;
        }
        scheduleRichRetranslate(ref.get());
    }

    private void scheduleRichRetranslate(JTextComponent target) {
        if (!alive || target == null || rewriting || richBusy || target.isEditable()) {
            return;
        }
        SwingUtilities.invokeLater(() -> {
            if (alive && !rewriting && !richBusy && target.isShowing()) {
                translateRichText(target);
            }
        });
    }

    private void detachListenersSafely() {
        if (SwingUtilities.isEventDispatchThread()) {
            detachAllListeners();
            return;
        }
        try {
            SwingUtilities.invokeAndWait(this::detachAllListeners);
        } catch (Throwable t) {
            // EDT 已关闭时只能直接摘，尽力而为
            detachAllListeners();
        }
    }

    private void detachAllListeners() {
        for (Map.Entry<Component, PropertyWatcher> entry : new ArrayList<>(watchers.entrySet())) {
            Component target = entry.getKey();
            PropertyWatcher watcher = entry.getValue();
            if (target == null) {
                continue;
            }
            for (String name : watcher.names) {
                try {
                    if (target instanceof JComponent jc) {
                        jc.removePropertyChangeListener(name, watcher);
                    } else if (target instanceof Window window) {
                        window.removePropertyChangeListener(name, watcher);
                    }
                } catch (Throwable ignored) {
                    // 组件可能已被销毁
                }
            }
        }
        watchers.clear();
        for (Runnable detach : new ArrayList<>(detachers.values())) {
            try {
                detach.run();
            } catch (Throwable ignored) {
                // 目标可能已被销毁
            }
        }
        detachers.clear();
        uninstallCellRenderers();
    }

    private void uninstallCellRenderers() {
        for (WeakReference<TableColumn> ref : new ArrayList<>(translatedColumns)) {
            TableColumn column = ref.get();
            if (column == null) {
                continue;
            }
            TableCellRenderer current = column.getCellRenderer();
            if (current instanceof TranslatingCellRenderer wrapper && wrapper.owner() == this) {
                try {
                    column.setCellRenderer(wrapper.original());
                } catch (Throwable ignored) {
                    // 表格可能已被销毁
                }
            }
        }
        translatedColumns.clear();
    }

    // ================================================================== 热点复核

    private void markHot(Component c) {
        if (c == null || !alive) {
            return;
        }
        if (hot.size() >= HOT_LIMIT) {
            compactHot();
            if (hot.size() >= HOT_LIMIT) {
                return;
            }
        }
        if (hotSet.add(c)) {
            hot.add(new WeakReference<>(c));
        }
    }

    private void compactHot() {
        int write = 0;
        for (int read = 0; read < hot.size(); read++) {
            if (hot.get(read).get() != null) {
                hot.set(write++, hot.get(read));
            }
        }
        if (write < hot.size()) {
            hot.subList(write, hot.size()).clear();
        }
        if (hotCursor > hot.size()) {
            hotCursor = 0;
        }
    }

    /** 只复核热点表；文本没变直接跳过，每次只处理 {@link #HOT_BATCH} 个，轮转覆盖。 */
    private void retranslateHot() {
        if (!alive || dict.isEmpty() || hot.isEmpty()) {
            return;
        }
        int size = hot.size();
        int done = 0;
        for (int guard = 0; guard < size && done < HOT_BATCH; guard++) {
            if (hotCursor >= hot.size()) {
                hotCursor = 0;
            }
            if (hot.isEmpty()) {
                break;
            }
            Component c = hot.get(hotCursor).get();
            if (c == null) {
                hot.remove(hotCursor);
                continue;
            }
            hotCursor++;
            done++;
            try {
                if (!c.isShowing()) {
                    continue;
                }
                String before = Reflect.quickText(c);
                if (before != null && before.equals(hotText.get(c))) {
                    continue; // 文本没变，上一轮已经翻过了
                }
                translateComponent(c, false);
                if (before != null) {
                    String after = Reflect.quickText(c);
                    if (after != null) {
                        hotText.put(c, after);
                    }
                }
            } catch (Throwable ignored) {
                // 单个组件失败无所谓
            }
        }
    }

    // ================================================================== 反射深扫

    private boolean deepDue(Component c, boolean force) {
        Long last = deepStamp.get(c);
        boolean dueByTime = last == null || System.currentTimeMillis() - last >= DEEP_MIN_GAP_MS;
        return (force || dueByTime) && deepBudget();
    }

    /** 每秒配额。日志面板这类每秒 new 组件的地方，不限流会一直全反射。 */
    private boolean deepBudget() {
        long second = System.currentTimeMillis() / 1000L;
        if (second != deepSecond) {
            deepSecond = second;
            deepUsed = 0;
        }
        return ++deepUsed <= DEEP_PER_SECOND;
    }

    private void deepScanComponent(Component c) {
        int[] hits = {0};
        boolean sawText = Reflect.deepScan(c, (field, value) -> {
            String hit = translateField(value);
            if (hit != null) {
                hits[0]++;
            }
            return hit;
        });
        if (hits[0] > 0) {
            deepRewrites += hits[0];
            if (c.isShowing()) {
                c.repaint();
            }
        }
        if (sawText) {
            deepStamp.put(c, System.currentTimeMillis());
            deepRetry.remove(c);
        } else {
            // 字段还是空的：过 10 秒再允许扫一次，别让空组件吃掉每秒配额
            deepStamp.put(c, System.currentTimeMillis() - DEEP_MIN_GAP_MS + DEEP_EMPTY_RESCAN_MS);
            scheduleDeepRetry(c);
        }
    }

    /** 深扫回调：只认整串命中，命中返回译文，否则 {@code null}。 */
    private String translateField(String value) {
        if (value == null || value.isEmpty() || value.length() > 400 || HtmlText.containsCjk(value)) {
            return null;
        }
        String probe = HtmlText.probe(value);
        String hit = dict.lookupLoose(probe);
        if (hit == null) {
            hit = dict.applyRules(probe);
        }
        if (hit == null) {
            hit = engine.numbered(dict, probe);
        }
        return hit == null || hit.equals(value) ? null : hit;
    }

    /** 每个组件最多补扫 3 次，防止"空 → 补扫 → 还是空"无限循环。 */
    private void scheduleDeepRetry(Component c) {
        Integer previous = deepRetry.get(c);
        int attempt = previous == null ? 0 : previous;
        if (attempt >= 3) {
            deepStamp.put(c, System.currentTimeMillis());
            return;
        }
        deepRetry.put(c, attempt + 1);
        once(600 + attempt * 900, () -> {
            if (!alive) {
                return;
            }
            deepStamp.remove(c);
            translateComponent(c, true);
        });
    }

    private void scheduleWindowRescan(Window window, int delayMillis) {
        once(delayMillis, () -> {
            if (window != null && window.isShowing()) {
                translateTree(window, 0, true);
            }
        });
    }

    // ================================================================== 字体

    private void applyFontIfNeeded() {
        Dictionary current = dict;
        if (!current.applyFont || fontApplied) {
            return;
        }
        SwingUtilities.invokeLater(() -> {
            if (alive && !fontApplied) {
                applyFont(current);
                fontApplied = true;
            }
        });
    }

    /** 覆盖 UI 字体，只有中文显示成方块时才需要（默认关闭）。 */
    private void applyFont(Dictionary dictionary) {
        try {
            String family = dictionary.fontFamily.isEmpty() ? pickCjkFamily() : dictionary.fontFamily;
            List<String> keys = new ArrayList<>();
            for (Object key : UIManager.getDefaults().keySet()) {
                if (key instanceof String name && name.endsWith(".font")) {
                    keys.add(name);
                }
            }
            // 先收集再写：边遍历边 put 会撞 ConcurrentModificationException
            for (String key : keys) {
                Font old = UIManager.getFont(key);
                if (old != null) {
                    UIManager.put(key, new Font(family, old.getStyle(), old.getSize()));
                }
            }
            for (Window w : Window.getWindows()) {
                if ((w instanceof Frame || w instanceof Dialog) && w.isShowing()) {
                    try {
                        SwingUtilities.updateComponentTreeUI(w);
                    } catch (Throwable ignored) {
                        // 个别组件重建失败无妨
                    }
                }
            }
            log("UI font overridden to " + family);
        } catch (Throwable t) {
            log("apply font failed: " + t);
        }
    }

    private static String pickCjkFamily() {
        String[] preferred = {"Microsoft YaHei UI", "Microsoft YaHei", "微软雅黑", "PingFang SC",
                "Noto Sans CJK SC", "Source Han Sans SC", "SimHei", "SimSun"};
        try {
            String[] available = GraphicsEnvironment.getLocalGraphicsEnvironment()
                    .getAvailableFontFamilyNames();
            for (String want : preferred) {
                for (String has : available) {
                    if (has.equalsIgnoreCase(want)) {
                        return has;
                    }
                }
            }
        } catch (Throwable ignored) {
            // 拿不到字体列表就用逻辑字体
        }
        return Font.SANS_SERIF;
    }

    // ================================================================== 旧实例清理

    /** {@code addAWTEventListener} 会包一层代理，不拆开就永远匹配不到旧实例。 */
    private static AWTEventListener unwrapListener(AWTEventListener listener) {
        return listener instanceof java.awt.event.AWTEventListenerProxy proxy ? proxy.getListener() : listener;
    }

    private void killStaleInstances() {
        try {
            for (AWTEventListener listener : Toolkit.getDefaultToolkit().getAWTEventListeners()) {
                if (listener == null) {
                    continue;
                }
                Object real = unwrapListener(listener);
                if (real == null || real == this
                        || !real.getClass().getName().equals(Translator.class.getName())) {
                    continue;
                }
                try {
                    java.lang.reflect.Method stopMethod = real.getClass().getMethod("stop");
                    // 跨 ClassLoader 属于不同运行时包，public 方法也要放开访问检查
                    stopMethod.setAccessible(true);
                    stopMethod.invoke(real);
                    log("stopped stale instance from a previous classloader");
                } catch (Throwable ignored) {
                    // 反射失败就交给卸载钩子
                }
            }
        } catch (Throwable ignored) {
            // 取监听器列表失败不影响启动
        }
    }

    private int countInstances() {
        int count = 0;
        try {
            for (AWTEventListener listener : Toolkit.getDefaultToolkit().getAWTEventListeners()) {
                Object real = unwrapListener(listener);
                if (real != null && real.getClass().getName().equals(Translator.class.getName())) {
                    count++;
                }
            }
        } catch (Throwable ignored) {
            return -1;
        }
        return count;
    }

    // ================================================================== 工具

    private static String buildVersion() {
        try {
            Package pkg = Translator.class.getPackage();
            String version = pkg == null ? null : pkg.getImplementationVersion();
            return version == null || version.isEmpty() ? "dev" : version;
        } catch (Throwable ignored) {
            return "dev";
        }
    }

    private void log(String message) {
        try {
            api.logging().logToOutput("[burp-suite-zh-cn-plugin] " + message);
        } catch (Throwable ignored) {
            // 日志通道不可用时静默
        }
    }

    private static <T> Set<T> newSet() {
        return Collections.newSetFromMap(new WeakHashMap<T, Boolean>());
    }
}
