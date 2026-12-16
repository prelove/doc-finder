package org.abitware.docfinder.util;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * 进程单实例管理：文件锁判断“是不是已有 DocFinder”，端口只负责传 ACTIVATE 消息。
 *
 * <p>旧实现直接用固定端口当身份：无关程序只要占了派生端口，第二次启动就会被误判成
 * “已有实例”并静默退出。文件锁只归真正的 DocFinder 实例持有，因此身份判断不再受
 * 端口占用影响；即使锁文件或消息端口不可用，应用也会尽量继续启动。</p>
 */
public final class SingleInstance implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(SingleInstance.class);
    private static final String LOCK_FILE_NAME = "docfinder.lock";
    private static final String PORT_FILE_NAME = "docfinder.port";
    private static final long PORT_PUBLISH_WAIT_MILLIS = 2000;
    private static final long PORT_PUBLISH_POLL_MILLIS = 100;

    // Linux/POSIX 的文件锁归整个进程所有：同 JVM 里再打开一次锁文件、随后关闭那个
    // 新 channel，可能把首实例 channel 上的锁一起放掉。登记本 JVM 已持锁的路径，
    // 第二次启动先走“已有实例”分支，绝不能为了试锁再打开第二个 channel。
    private static final Set<Path> LOCK_PATHS_HELD_BY_THIS_JVM = ConcurrentHashMap.newKeySet();
    private static final Object LOCK_REGISTRY_GUARD = new Object();

    private final ServerSocket server;
    private final FileChannel lockChannel;
    private final FileLock fileLock;
    private final Path lockPath;
    private final Path portFile;
    private final AtomicBoolean closeOnce = new AtomicBoolean();
    private final ExecutorService es = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "single-instance-listener");
        t.setDaemon(true);
        return t;
    });
    private volatile boolean closed = false;

    private SingleInstance(ServerSocket server, FileChannel lockChannel, FileLock fileLock,
                           Path lockPath, Path portFile) {
        this.server = server;
        this.lockChannel = lockChannel;
        this.fileLock = fileLock;
        this.lockPath = lockPath;
        this.portFile = portFile;
    }

    /** Port derivation includes the OS user so two accounts on a shared
     *  machine cannot collide — a foreign user's instance would otherwise
     *  look like "already running" and a second launch would exit silently. */
    private static int portFor(String appId) {
        int base = 44121;
        String user = System.getProperty("user.name", "");
        return base + (Math.abs(Objects.hash(appId, user)) % 2000);
    }

    /** 尝试成为首实例；成功返回 SingleInstance（需保留引用以便 close），确认已有实例时返回 null 并已尽力发送激活消息。 */
    public static SingleInstance tryAcquire(String appId, Consumer<String> onActivate) {
        return tryAcquire(appId, AppPaths.getBaseDir(), portFor(appId), onActivate);
    }

    /** 测试接缝：由调用方指定数据目录与派生端口，避免测试占用真实用户目录和固定端口。 */
    static SingleInstance tryAcquire(String appId, Path baseDir, int derivedPort, Consumer<String> onActivate) {
        Objects.requireNonNull(appId, "appId");
        Objects.requireNonNull(baseDir, "baseDir");
        Objects.requireNonNull(onActivate, "onActivate");

        LockAcquisition lockAcquisition = acquireInstanceLock(baseDir);
        if (lockAcquisition.alreadyRunning) {
            // 只有拿到锁证据才允许返回 null：端口不通、锁文件读不了都不能杀死本次启动。
            // 首实例拿锁到写端口之间有短暂窗口，次实例有界等待它发布实际端口。
            int messagePort = readMessagePortWithWait(baseDir, derivedPort);
            sendActivateTo(messagePort);
            return null;
        }

        if (lockAcquisition.lock != null) {
            // 上次异常退出可能留下旧端口号。新锁持有者先清掉它再绑定和发布自己的端口，
            // 否则窗口期启动的次实例会拿着旧号码叫醒一个不存在的进程，然后自己退出。
            deleteStaleMessagePortFile(baseDir);
        }

        ServerSocket messageServer = bindMessageServer(derivedPort);
        if (messageServer != null) {
            writeMessagePort(baseDir, messageServer.getLocalPort());
            SingleInstance inst = new SingleInstance(messageServer, lockAcquisition.channel, lockAcquisition.lock,
                    lockAcquisition.lockPath, baseDir.resolve(PORT_FILE_NAME));
            inst.startAcceptLoop(onActivate);
            return inst;
        }

        // 没有消息端口只是失去“二次启动唤醒首实例”的能力；它绝不能反过来阻止首实例启动。
        log.warn("Single-instance activation listener is unavailable; continuing without it.");
        return new SingleInstance(null, lockAcquisition.channel, lockAcquisition.lock,
                lockAcquisition.lockPath, baseDir.resolve(PORT_FILE_NAME));
    }

    /**
     * 获取实例身份锁。tryLock 返回 null 或报告重叠锁才说明确有持锁实例；
     * 其他打开/加锁失败只说明本机文件系统不允许使用这把锁，不应阻断应用。
     */
    private static LockAcquisition acquireInstanceLock(Path baseDir) {
        FileChannel channel = null;
        try {
            Files.createDirectories(baseDir);
            Path lockPath = baseDir.resolve(LOCK_FILE_NAME).toAbsolutePath().normalize();
            synchronized (LOCK_REGISTRY_GUARD) {
                if (LOCK_PATHS_HELD_BY_THIS_JVM.contains(lockPath)) {
                    return LockAcquisition.alreadyRunning();
                }

                channel = FileChannel.open(lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                try {
                    FileLock lock = channel.tryLock();
                    if (lock == null) {
                        closeQuietly(channel);
                        return LockAcquisition.alreadyRunning();
                    }
                    LOCK_PATHS_HELD_BY_THIS_JVM.add(lockPath);
                    return LockAcquisition.acquired(channel, lock, lockPath);
                } catch (OverlappingFileLockException overlap) {
                    closeQuietly(channel);
                    return LockAcquisition.alreadyRunning();
                } catch (IOException lockingFailure) {
                    closeQuietly(channel);
                    log.warn("Could not lock {}. Continuing as an unlocked first instance.", lockPath, lockingFailure);
                    return LockAcquisition.unlocked();
                }
            }
        } catch (IOException openFailure) {
            // 旧代码里任何端口/IO 异常都可能让应用直接退出；这里明确降级，宁可不做
            // 单实例保护，也不能因为锁文件所在目录不可写而不让用户打开应用。
            log.warn("Could not open the single-instance lock under {}. Continuing as an unlocked first instance.",
                    baseDir, openFailure);
            return LockAcquisition.unlocked();
        }
    }

    /**
     * 依次尝试派生端口到派生端口+9；这些端口被占只影响 ACTIVATE 通道，不再代表已有实例。
     * 全部失败时改绑临时端口，尽量保留唤醒能力。
     */
    private static ServerSocket bindMessageServer(int derivedPort) {
        int lastPort = Math.min(derivedPort + 9, 65535);
        for (int candidate = derivedPort; candidate <= lastPort; candidate++) {
            try {
                return bindLoopback(candidate);
            } catch (IOException ignored) {
                // 单个端口被占是预期情况，继续顺延；真正无法建立任何监听时在下面统一记 warn。
            }
        }

        try {
            ServerSocket ephemeral = bindLoopback(0);
            log.warn("Ports {}-{} are unavailable; using ephemeral port {} for single-instance activation.",
                    derivedPort, lastPort, ephemeral.getLocalPort());
            return ephemeral;
        } catch (IOException ephemeralFailure) {
            log.warn("Could not bind any loopback port for single-instance activation.", ephemeralFailure);
            return null;
        }
    }

    private static ServerSocket bindLoopback(int port) throws IOException {
        ServerSocket ss = new ServerSocket();
        try {
            ss.setReuseAddress(true);
            ss.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port));
            return ss;
        } catch (IOException failure) {
            try { ss.close(); } catch (IOException closeFailure) { failure.addSuppressed(closeFailure); }
            throw failure;
        }
    }

    /** 首实例写实际监听端口，次实例据此唤醒它；写失败只降低可发现性，不影响启动。 */
    private static void writeMessagePort(Path baseDir, int actualPort) {
        try {
            Files.writeString(baseDir.resolve(PORT_FILE_NAME), actualPort + "\n", StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
        } catch (IOException writeFailure) {
            log.warn("Could not write the single-instance activation port file under {}.", baseDir, writeFailure);
        }
    }

    /** 旧实例可能崩溃而留下 port 文件；新锁持有者在发布自己的端口前先清掉它。 */
    private static void deleteStaleMessagePortFile(Path baseDir) {
        try {
            Files.deleteIfExists(baseDir.resolve(PORT_FILE_NAME));
        } catch (IOException deleteFailure) {
            log.warn("Could not remove a stale single-instance port file under {}.", baseDir, deleteFailure);
        }
    }

    /** 次实例单次读取实际端口；文件缺失、损坏或端口号越界时返回 fallbackPort。 */
    private static int readMessagePort(Path baseDir, int fallbackPort) {
        try {
            String text = Files.readString(baseDir.resolve(PORT_FILE_NAME), StandardCharsets.UTF_8).trim();
            int port = Integer.parseInt(text);
            if (port >= 1 && port <= 65535) return port;
        } catch (IOException | NumberFormatException ignored) {
        }
        return fallbackPort;
    }

    /**
     * 次实例最多等约 2 秒让首实例发布端口。等待必须有界：首实例如果根本没能
     * 绑定消息端口，次实例不能卡在启动路上，只能退回派生端口做最后一次尽力尝试。
     */
    private static int readMessagePortWithWait(Path baseDir, int fallbackPort) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(PORT_PUBLISH_WAIT_MILLIS);
        while (true) {
            int port = readMessagePort(baseDir, 0);
            if (port > 0) return port;
            long remainingNanos = deadline - System.nanoTime();
            if (remainingNanos <= 0) return fallbackPort;
            long sleepMillis = Math.min(PORT_PUBLISH_POLL_MILLIS,
                    Math.max(1, TimeUnit.NANOSECONDS.toMillis(remainingNanos)));
            try {
                Thread.sleep(sleepMillis);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return fallbackPort;
            }
        }
    }

    private void startAcceptLoop(Consumer<String> onActivate) {
        es.execute(() -> {
            byte[] buf = new byte[64];
            while (!closed) {
                try (Socket c = server.accept();
                     InputStream is = c.getInputStream()) {
                    int n = is.read(buf);
                    String cmd = (n > 0) ? new String(buf, 0, n, StandardCharsets.UTF_8).trim() : "";
                    if ("ACTIVATE".equalsIgnoreCase(cmd)) {
                        onActivate.accept(cmd);
                    }
                } catch (IOException e) {
                    if (!closed) {
                        // 短暂异常忽略，循环继续；close() 会把 closed=true 并关闭 server
                    }
                }
            }
        });
    }

    @Override public void close() {
        if (!closeOnce.compareAndSet(false, true)) return;
        closed = true;
        if (server != null) {
            try { server.close(); } catch (IOException ignore) {}
        }
        es.shutdownNow();

        // port 文件要在仍持有实例锁时删除，后继实例拿到锁之前不会写入自己的端口。
        // 删前比对内容：若文件已被别人改写，本实例绝不能把别人的入口顺手删掉。
        removeOwnedMessagePortFile();

        synchronized (LOCK_REGISTRY_GUARD) {
            if (fileLock != null) {
                try { fileLock.release(); } catch (IOException ignore) {}
            }
            if (lockChannel != null) {
                try { lockChannel.close(); } catch (IOException ignore) {}
            }
            if (lockPath != null) {
                LOCK_PATHS_HELD_BY_THIS_JVM.remove(lockPath);
            }
        }
    }

    private void removeOwnedMessagePortFile() {
        if (server == null || portFile == null) return;
        int actualPort = server.getLocalPort();
        if (actualPort < 1) return;
        int publishedPort = readMessagePort(portFile.getParent(), 0);
        if (publishedPort != actualPort) return;
        try {
            Files.deleteIfExists(portFile);
        } catch (IOException deleteFailure) {
            log.warn("Could not remove the single-instance activation port file {}.", portFile, deleteFailure);
        }
    }

    /** 供次实例主动激活（当你想从脚本/其他进程触发时可用） */
    public static void sendActivate(String appId) {
        Path baseDir = AppPaths.getBaseDir();
        sendActivateTo(readMessagePort(baseDir, portFor(appId)));
    }

    /** ACTIVATE 是尽力而为的消息：对端不存在、尚未就绪或被无关程序占用都不许抛出。 */
    private static void sendActivateTo(int port) {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress("127.0.0.1", port), 1000);
            try (OutputStream os = s.getOutputStream()) {
                os.write("ACTIVATE\n".getBytes(StandardCharsets.UTF_8));
                os.flush();
            }
        } catch (IOException ignore) {}
    }

    private static void closeQuietly(FileChannel channel) {
        try { channel.close(); } catch (IOException ignore) {}
    }

    private static final class LockAcquisition {
        private final FileChannel channel;
        private final FileLock lock;
        private final Path lockPath;
        private final boolean alreadyRunning;

        private LockAcquisition(FileChannel channel, FileLock lock, Path lockPath, boolean alreadyRunning) {
            this.channel = channel;
            this.lock = lock;
            this.lockPath = lockPath;
            this.alreadyRunning = alreadyRunning;
        }

        static LockAcquisition acquired(FileChannel channel, FileLock lock, Path lockPath) {
            return new LockAcquisition(channel, lock, lockPath, false);
        }

        static LockAcquisition alreadyRunning() {
            return new LockAcquisition(null, null, null, true);
        }

        static LockAcquisition unlocked() {
            return new LockAcquisition(null, null, null, false);
        }
    }
}
