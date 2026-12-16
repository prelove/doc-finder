package org.abitware.docfinder.util;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class SingleInstanceTest {
    @TempDir Path baseDir;

    @Test
    void shouldStartWhenDerivedPortOccupiedByForeignProgram() throws Exception {
        int derivedPort = freePort();
        try (ServerSocket foreign = new ServerSocket()) {
            foreign.bind(new InetSocketAddress("127.0.0.1", derivedPort));

            SingleInstance first = SingleInstance.tryAcquire("docfinder-test", baseDir, derivedPort, cmd -> { });
            assertNotNull(first, "a foreign program occupying the message port must not look like a running DocFinder");
            first.close();

            try (SingleInstance reacquired = SingleInstance.tryAcquire("docfinder-test", baseDir, derivedPort, cmd -> { })) {
                assertNotNull(reacquired, "closing the first instance must release the instance identity");
            }
        }
    }

    @Test
    void shouldReturnNullAndActivateWhenInstanceAlreadyRunning() throws Exception {
        int derivedPort = freePort();
        CountDownLatch activated = new CountDownLatch(1);
        SingleInstance first = SingleInstance.tryAcquire("docfinder-test", baseDir, derivedPort,
                cmd -> activated.countDown());
        try {
            assertNotNull(first);

            SingleInstance second = SingleInstance.tryAcquire("docfinder-test", baseDir, derivedPort, cmd -> { });
            assertNull(second, "the holder of the instance lock is the one running instance");

            assertTrue(activated.await(5, TimeUnit.SECONDS), "the running instance must receive ACTIVATE");

            SingleInstance third = SingleInstance.tryAcquire("docfinder-test", baseDir, derivedPort, cmd -> { });
            if (third != null) third.close();
            assertNull(third, "a rejected same-JVM attempt must not release the first instance's lock");
        } finally {
            if (first != null) first.close();
        }

        try (SingleInstance afterClose = SingleInstance.tryAcquire("docfinder-test", baseDir, derivedPort, cmd -> { })) {
            assertNotNull(afterClose, "closing the first instance must make the identity available again");
        }
    }

    @Test
    void shouldKeepFirstInstanceLockWhenSameJvmSecondAttemptIsRejected() throws Exception {
        int derivedPort = freePort();
        SingleInstance first = SingleInstance.tryAcquire("docfinder-test", baseDir, derivedPort, cmd -> { });
        try {
            assertNotNull(first);

            SingleInstance second = SingleInstance.tryAcquire("docfinder-test", baseDir, derivedPort, cmd -> { });
            assertNull(second);

            assertTrue(probeLockFromSeparateProcess(baseDir.resolve("docfinder.lock")).contains("BLOCKED"),
                    "rejecting a second same-JVM attempt must not release the first instance's OS file lock");
        } finally {
            if (first != null) first.close();
        }
        assertTrue(probeLockFromSeparateProcess(baseDir.resolve("docfinder.lock")).contains("ACQUIRED"),
                "closing the first instance must release the OS file lock for other processes");
    }

    @Test
    void shouldReplaceStalePortFileAndRemoveItOnClose() throws Exception {
        int derivedPort = freePort();
        Path portFile = baseDir.resolve("docfinder.port");
        Files.writeString(portFile, "1\n", StandardCharsets.UTF_8);

        SingleInstance first = SingleInstance.tryAcquire("docfinder-test", baseDir, derivedPort, cmd -> { });
        assertNotNull(first);
        assertEquals(String.valueOf(derivedPort), Files.readString(portFile, StandardCharsets.UTF_8).trim(),
                "the new lock holder must publish its own activation port over stale content");

        first.close();
        assertTrue(Files.notExists(portFile), "closing the port owner must remove its stale activation pointer");
    }

    @Test
    void shouldReacquireAfterClose() throws Exception {
        int derivedPort = freePort();
        SingleInstance first = SingleInstance.tryAcquire("docfinder-test", baseDir, derivedPort, cmd -> { });
        assertNotNull(first);
        first.close();

        try (SingleInstance reacquired = SingleInstance.tryAcquire("docfinder-test", baseDir, derivedPort, cmd -> { })) {
            assertNotNull(reacquired);
        }
    }

    private static String probeLockFromSeparateProcess(Path lockFile) throws Exception {
        Path source = Files.writeString(lockFile.getParent().resolve("LockFileProbe.java"), """
                import java.nio.channels.FileChannel;
                import java.nio.channels.FileLock;
                import java.nio.channels.OverlappingFileLockException;
                import java.nio.file.Path;
                import java.nio.file.StandardOpenOption;

                class LockFileProbe {
                    public static void main(String[] args) throws Exception {
                        try (FileChannel channel = FileChannel.open(Path.of(args[0]),
                                StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
                            FileLock lock = channel.tryLock();
                            if (lock == null) {
                                System.out.println("BLOCKED");
                            } else {
                                lock.release();
                                System.out.println("ACQUIRED");
                            }
                        } catch (OverlappingFileLockException overlap) {
                            System.out.println("BLOCKED");
                        }
                    }
                }
                """, StandardCharsets.UTF_8);
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        Process process = new ProcessBuilder(java, source.toString(), lockFile.toString())
                .redirectErrorStream(true)
                .start();
        if (!process.waitFor(10, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            fail("lock probe process did not finish");
        }
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, process.exitValue(), output);
        return output;
    }

    private static int freePort() throws Exception {
        try (ServerSocket probe = new ServerSocket(0)) {
            return probe.getLocalPort();
        }
    }
}
