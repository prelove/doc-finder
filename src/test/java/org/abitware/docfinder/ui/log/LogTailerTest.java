package org.abitware.docfinder.ui.log;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

import static org.junit.jupiter.api.Assertions.*;

class LogTailerTest {
    @TempDir Path temporary;
    private Path log;

    @BeforeEach
    void setUp() {
        log = temporary.resolve("docfinder.log");
    }

    @Test
    void shouldReturnLastLinesThenOnlyNewOnes() throws Exception {
        append("a\r\nb\r\nc\r\n");
        LogTailer tailer = new LogTailer(log);
        assertEquals(new LogTailer.Chunk("b\nc\n", true), tailer.tail(2));
        assertTrue(tailer.poll(2).isEmpty());
        append("d\r\n");
        assertEquals(new LogTailer.Chunk("d\n", false), tailer.poll(2));
        assertEquals("a\nb\nc\nd\n", tailer.history(10));
        assertEquals("d\n", tailer.history(1));
    }

    @Test
    void shouldHoldUnfinishedLineUntilItEnds() throws Exception {
        append("a\n合");
        LogTailer tailer = new LogTailer(log);
        assertEquals("a\n", tailer.tail(5).text());
        assertTrue(tailer.poll(5).isEmpty());
        append("同\n");
        assertEquals("合同\n", tailer.poll(5).text());
    }

    @Test
    void shouldFindLinesAcrossBlocks() throws Exception {
        String line = "长".repeat(30_000) + "\n";
        append("first\n" + line + line);
        assertEquals(line + line, new LogTailer(log).tail(2).text());
    }

    @Test
    void shouldContinueWithNewFileAfterRollover() throws Exception {
        append("old 1\nold 2\n");
        LogTailer tailer = new LogTailer(log);
        tailer.tail(5);
        Files.move(log, temporary.resolve("docfinder.1.log"));
        // 新文件比旧文件长，只看大小无法发现滚动。
        append("new 1\nnew 2\nnew 3\n");
        assertNull(tailer.history(5));
        assertEquals(new LogTailer.Chunk("new 1\nnew 2\nnew 3\n", false), tailer.poll(5));

        Files.delete(log);
        append("n\n");
        assertEquals("n\n", tailer.poll(5).text());
    }

    @Test
    void shouldSkipToEndWhenFarBehind() throws Exception {
        append("start\n");
        LogTailer tailer = new LogTailer(log);
        tailer.tail(5);
        append(("x".repeat(1023) + "\n").repeat((int) (LogTailer.MAX_BACKLOG / 1024) + 1) + "end\n");
        assertEquals(new LogTailer.Chunk("end\n", true), tailer.poll(1));
    }

    @Test
    void shouldReadPastUndecodableBytes() throws Exception {
        Files.write(log, "中文\nplain\n".getBytes(Charset.forName("GBK")));
        assertTrue(new LogTailer(log).tail(5).text().endsWith("\nplain\n"));
    }

    private void append(String text) throws IOException {
        Files.writeString(log, text, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }
}
