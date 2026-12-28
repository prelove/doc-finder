package org.abitware.docfinder.ui.log;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;

/**
 * 类似 {@code tail -F}：只读取上次之后新增的完整行，并能识别日志滚动。
 * 每次读取后立即关闭文件，避免在 Windows 上妨碍日志改名。非线程安全，只应由一个线程调用。
 */
public final class LogTailer {
    /** 读到的文本；reset 为 true 时应替换已有内容，否则追加。 */
    public record Chunk(String text, boolean reset) {
        public boolean isEmpty() {
            return !reset && text.isEmpty();
        }
    }

    private static final int BLOCK = 64 * 1024;
    private static final int FINGERPRINT = 256;
    /** 积压超过该值时直接跳到末尾，不逐段补读。 */
    static final long MAX_BACKLOG = 8L * 1024 * 1024;

    private final Path file;
    /** 已交付内容的末尾，总是位于换行符之后。 */
    private long offset;
    /** offset 之前的若干字节，用来判断文件是否已被换成新的。 */
    private byte[] fingerprint = new byte[0];

    public LogTailer(Path file) {
        this.file = file;
    }

    /** 重新定位到文件末尾，返回最后若干完整行。 */
    public Chunk tail(int lines) throws IOException {
        try (FileChannel channel = open()) {
            return tail(channel, lines);
        }
    }

    /** 返回截至当前位置的最后若干行，不前进；文件已滚动时返回 null。 */
    public String history(int lines) throws IOException {
        try (FileChannel channel = open()) {
            if (replaced(channel)) return null;
            return decode(read(channel, startOfLastLines(channel, offset, lines), offset));
        }
    }

    /** 返回上次之后新增的完整行；积压过多时改为返回最后若干行。 */
    public Chunk poll(int lines) throws IOException {
        try (FileChannel channel = open()) {
            if (replaced(channel)) {
                offset = 0;
                fingerprint = new byte[0];
            }
            long size = channel.size();
            if (size - offset > MAX_BACKLOG) return tail(channel, lines);
            byte[] bytes = read(channel, offset, size);
            int end = bytes.length;
            while (end > 0 && bytes[end - 1] != '\n') end--;
            if (end == 0) return new Chunk("", false);
            moveTo(channel, offset + end);
            return new Chunk(decode(Arrays.copyOf(bytes, end)), false);
        }
    }

    private FileChannel open() throws IOException {
        return FileChannel.open(file, StandardOpenOption.READ);
    }

    private Chunk tail(FileChannel channel, int lines) throws IOException {
        // 末尾没有换行的半行留给下一次 poll。
        long end = startOfLastLines(channel, channel.size(), 0);
        long start = startOfLastLines(channel, end, lines);
        String text = decode(read(channel, start, end));
        moveTo(channel, end);
        return new Chunk(text, true);
    }

    private boolean replaced(FileChannel channel) throws IOException {
        return channel.size() < offset
                || !Arrays.equals(fingerprint, read(channel, offset - fingerprint.length, offset));
    }

    private void moveTo(FileChannel channel, long position) throws IOException {
        fingerprint = read(channel, Math.max(0, position - FINGERPRINT), position);
        offset = position;
    }

    /** 从 end 向前找第 lines + 1 个换行，返回其后一个字节的位置。 */
    private static long startOfLastLines(FileChannel channel, long end, int lines) throws IOException {
        int remaining = lines;
        for (long blockEnd = end; blockEnd > 0; ) {
            long blockStart = Math.max(0, blockEnd - BLOCK);
            byte[] block = read(channel, blockStart, blockEnd);
            for (int i = block.length - 1; i >= 0; i--) {
                if (block[i] == '\n' && remaining-- == 0) return blockStart + i + 1;
            }
            blockEnd = blockStart;
        }
        return 0;
    }

    private static byte[] read(FileChannel channel, long from, long to) throws IOException {
        ByteBuffer buffer = ByteBuffer.allocate(Math.toIntExact(to - from));
        while (buffer.hasRemaining()) {
            if (channel.read(buffer, from + buffer.position()) < 0) break;
        }
        return Arrays.copyOf(buffer.array(), buffer.position());
    }

    /** 无法识别的字节显示为替换字符，不让一处坏编码挡住整份日志。 */
    private static String decode(byte[] bytes) {
        return new String(bytes, StandardCharsets.UTF_8).replace("\r", "");
    }
}
