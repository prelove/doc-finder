package org.abitware.docfinder.web;

import com.sun.net.httpserver.HttpExchange;
import org.abitware.docfinder.search.SearchErrorMessages;
import org.abitware.docfinder.search.SearchException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

/**
 * Web 端读取文件的唯一入口：只放行位于用户所选索引来源之内的路径。
 *
 * <p>分两步判定，顺序不能颠倒：
 * <ol>
 *   <li>纯词法比较，不做任何 I/O。来源之外的路径在此被拒，既不泄露文件是否存在，
 *       也不会让服务器去连接请求者指定的 UNC 主机（Windows 会随之发送登录凭据）。</li>
 *   <li>解析符号链接后再比较真实路径，来源内指向外部的链接同样被拒；
 *       指向另一个已选来源的链接仍可访问。</li>
 * </ol>
 *
 * <p>来源列表每次请求重新读取，增删来源立即生效；读取失败时拒绝访问。
 */
final class WebFileAccess {

    private static final Logger log = LoggerFactory.getLogger(WebFileAccess.class);

    /** 测试接缝：判断两个路径是否为同一文件系统对象。 */
    interface SameFile {
        boolean test(Path a, Path b) throws IOException;
    }

    /** 已放行的文件：requested 用于显示名称与类型判断，real 用于实际读取。 */
    record Resolved(Path requested, Path real) {
        boolean isDirectory() {
            return Files.isDirectory(real);
        }

        String name() {
            Path name = requested.getFileName();
            return name == null ? requested.toString() : name.toString();
        }
    }

    /** 拒绝访问的原因，可直接作为 HTTP 响应发送。 */
    static final class DeniedException extends Exception {
        final int status;
        private final String json;

        private DeniedException(int status, String json) {
            super(json, null, false, false);
            this.status = status;
            this.json = json;
        }

        static DeniedException of(int status, String error) {
            return new DeniedException(status, "{\"error\":\"" + SearchHandler.escapeJson(error) + "\"}");
        }

        void send(HttpExchange exchange) throws IOException {
            SearchHandler.sendJson(exchange, status, json);
        }
    }

    private final SourcesHandler.RootsLoader rootsLoader;

    WebFileAccess(SourcesHandler.RootsLoader rootsLoader) {
        this.rootsLoader = rootsLoader;
    }

    /** 解析并校验请求路径；返回的文件或目录在校验时确实存在。 */
    Resolved resolve(String rawPath) throws DeniedException {
        if (rawPath == null || rawPath.trim().isEmpty()) {
            throw DeniedException.of(400, "Missing 'path' parameter");
        }
        Path requested = parse(rawPath);

        List<Path> matching = new ArrayList<>();
        List<Path> others = new ArrayList<>();
        for (Path root : loadRoots()) {
            Path normalized = root.toAbsolutePath().normalize();
            (requested.startsWith(normalized) ? matching : others).add(normalized);
        }
        if (matching.isEmpty()) throw outside();

        Path real;
        try {
            real = requested.toRealPath();
        } catch (IOException e) {
            throw DeniedException.of(404, "File not found");
        }
        // 先查词法匹配的来源；只有链接离开该来源时才访问其余来源，
        // 避免一个离线的网络来源拖慢所有正常预览。
        if (!insideAny(real, matching) && !insideAny(real, others)) throw outside();
        return new Resolved(requested, real);
    }

    /** 同 {@link #resolve}，但目录按“文件不存在”处理。 */
    Resolved resolveFile(String rawPath) throws DeniedException {
        Resolved file = resolve(rawPath);
        if (file.isDirectory()) throw DeniedException.of(404, "File not found");
        return file;
    }

    private static Path parse(String rawPath) throws DeniedException {
        Path path;
        try {
            path = Paths.get(rawPath);
        } catch (InvalidPathException e) {
            throw DeniedException.of(400, "Invalid path");
        }
        if (!path.isAbsolute()) throw DeniedException.of(400, "Invalid path");
        // 按路径段判断，“报告..pdf”这类合法文件名不受影响。
        for (Path segment : path) {
            if ("..".equals(segment.toString())) throw DeniedException.of(400, "Invalid path");
        }
        return path.normalize();
    }

    private List<Path> loadRoots() throws DeniedException {
        try {
            return rootsLoader.load();
        } catch (IOException e) {
            log.warn("Refusing web file access: source folders could not be loaded", e);
            SearchException.Code code = SearchException.Code.SOURCE_CONFIG_UNAVAILABLE;
            throw new DeniedException(503, "{\"error\":\""
                    + SearchHandler.escapeJson(SearchErrorMessages.forCode(code))
                    + "\",\"code\":\"" + code.name() + "\"}");
        }
    }

    private static DeniedException outside() {
        return DeniedException.of(403, "File is outside the indexed folders");
    }

    private static boolean insideAny(Path real, List<Path> roots) {
        for (Path root : roots) {
            try {
                if (isInside(real, root.toRealPath(), Files::isSameFile)) return true;
            } catch (IOException ignored) {
                // 来源离线或已删除：无法证明文件在其中，继续检查其余来源。
            }
        }
        return false;
    }

    /**
     * 真实路径比较。Windows 映射盘上，解析过链接的路径可能变成 {@code \\server\share\...}，
     * 而来源仍是 {@code Z:\...}；前缀不同时改为逐级比较上级目录是否就是来源目录。
     */
    static boolean isInside(Path real, Path realRoot, SameFile sameFile) throws IOException {
        if (real.startsWith(realRoot)) return true;
        for (Path parent = real.getParent(); parent != null; parent = parent.getParent()) {
            if (sameFile.test(parent, realRoot)) {
                // 个别网络文件系统不提供文件标识，会把所有文件都判为相同；
                // 文件不可能与其上级目录相同，出现这种情况时结果不可信，按拒绝处理。
                return !sameFile.test(real, realRoot);
            }
        }
        return false;
    }
}
