package org.abitware.docfinder.web;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Map;

/**
 * 处理 GET /api/preview 请求，返回文件的文本预览（最多 8 KB）。
 * 查询参数:
 *   path – 文件的绝对路径（必填）
 *
 * 安全说明: 仅允许读取已配置索引来源之内的路径，见 {@link WebFileAccess}。
 */
class PreviewHandler implements HttpHandler {

    /** 预览返回的最大字节数 */
    private static final int MAX_PREVIEW_BYTES = 8 * 1024;

    private final WebFileAccess access;

    PreviewHandler(WebFileAccess access) {
        this.access = access;
    }

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            SearchHandler.sendText(exchange, 405, "Method Not Allowed");
            return;
        }

        Map<String, String> params = SearchHandler.parseQuery(exchange.getRequestURI());
        WebFileAccess.Resolved file;
        try {
            file = access.resolve(params.get("path"));
        } catch (WebFileAccess.DeniedException denied) {
            denied.send(exchange);
            return;
        }

        Path filePath = file.real();
        String shownPath = file.requested().toString();
        if (file.isDirectory()) {
            String name = file.name();
            String json = "{\"path\":\"" + SearchHandler.escapeJson(shownPath) + "\","
                    + "\"name\":\"" + SearchHandler.escapeJson(name) + "\","
                    + "\"directory\":true,\"text\":\"[Directory]\"}";
            SearchHandler.sendJson(exchange, 200, json);
            return;
        }

        // 读取文件头部内容
        byte[] buf = new byte[MAX_PREVIEW_BYTES];
        int read = 0;
        try (InputStream is = Files.newInputStream(filePath, StandardOpenOption.READ)) {
            read = is.read(buf, 0, buf.length);
        } catch (IOException e) {
            SearchHandler.sendJson(exchange, 500, "{\"error\":\"Cannot read file: " + SearchHandler.escapeJson(e.getMessage()) + "\"}");
            return;
        }

        if (read <= 0) {
            String json = "{\"path\":\"" + SearchHandler.escapeJson(shownPath) + "\","
                    + "\"text\":\"\",\"truncated\":false}";
            SearchHandler.sendJson(exchange, 200, json);
            return;
        }

        // 二进制探测：前 512 字节含 NUL 则标为 binary
        int probe = Math.min(read, 512);
        boolean binary = false;
        for (int i = 0; i < probe; i++) {
            if (buf[i] == 0) { binary = true; break; }
        }

        if (binary) {
            SearchHandler.sendJson(exchange, 200,
                    "{\"path\":\"" + SearchHandler.escapeJson(shownPath) + "\","
                    + "\"text\":\"[Binary file – no text preview]\",\"truncated\":false}");
            return;
        }

        Charset cs = detectCharset(buf, read);
        String text = new String(buf, 0, read, cs);
        boolean truncated = Files.size(filePath) > MAX_PREVIEW_BYTES;

        String json = "{\"path\":\"" + SearchHandler.escapeJson(shownPath) + "\","
                + "\"text\":\"" + SearchHandler.escapeJson(text) + "\","
                + "\"truncated\":" + truncated + "}";
        SearchHandler.sendJson(exchange, 200, json);
    }

    /** 简单的 UTF-8 / UTF-16 / Latin-1 字符集探测 */
    private static Charset detectCharset(byte[] buf, int len) {
        // BOM 检测
        if (len >= 3 && (buf[0] & 0xFF) == 0xEF && (buf[1] & 0xFF) == 0xBB && (buf[2] & 0xFF) == 0xBF) {
            return StandardCharsets.UTF_8;
        }
        if (len >= 2 && (buf[0] & 0xFF) == 0xFF && (buf[1] & 0xFF) == 0xFE) {
            return StandardCharsets.UTF_16LE;
        }
        if (len >= 2 && (buf[0] & 0xFF) == 0xFE && (buf[1] & 0xFF) == 0xFF) {
            return StandardCharsets.UTF_16BE;
        }
        // 尝试 UTF-8 有效性检查（简单计数法）
        try {
            new String(buf, 0, len, StandardCharsets.UTF_8).getBytes(StandardCharsets.UTF_8);
            return StandardCharsets.UTF_8;
        } catch (Exception e) {
            return StandardCharsets.ISO_8859_1;
        }
    }
}
