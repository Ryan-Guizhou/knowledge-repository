import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.Executors;
import static java.nio.charset.StandardCharsets.UTF_8;

/** 本地单用户手册服务。 */
public final class Main {
    private record Snapshot(Map<String,String> docs, Index index) {}
    private final Models models = Models.config();
    private final Path data = Path.of(System.getenv().getOrDefault("DATA_DIR","data"));
    private volatile Snapshot current;

    private Main() throws Exception {
        Files.createDirectories(data);
        var docs = new TreeMap<String,String>();
        for (Path folder : List.of(Path.of("examples"),data)) {
            try (var files = Files.list(folder)) {
                for (Path file : files.toList()) {
                    String name = file.getFileName().toString();
                    if (valid(name) && Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS))
                        docs.put(name,Files.readString(file));
                }
            }
        }
        current = new Snapshot(docs,new Index(docs,models));
    }

    private static boolean valid(String name) {
        return name.matches("[\\p{L}0-9_-][\\p{L}0-9_ .-]{0,79}\\.(md|txt)");
    }

    private synchronized void update(String name, String text, boolean delete) throws Exception {
        if (!valid(name) || Files.exists(Path.of("examples",name)))
            throw new IllegalArgumentException("请使用新的 .md 或 .txt 文件名，示例只读");
        var docs = new TreeMap<>(current.docs);
        if (delete) {
            if (docs.remove(name) == null) throw new IllegalArgumentException("文档不存在");
        } else {
            if (text.isBlank()) throw new IllegalArgumentException("文档内容为空");
            docs.put(name,text);
        }
        Snapshot next = new Snapshot(docs,new Index(docs,models));
        if (delete) Files.delete(data.resolve(name));
        else {
            var temp = Files.createTempFile(data,"import-",".tmp");
            try {
                Files.writeString(temp,text);
                Files.move(temp,data.resolve(name),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(temp);
            }
        }
        current = next;
    }

    private Object ask(String question) throws Exception {
        if (question.isBlank() || question.length() > 500) throw new IllegalArgumentException("问题需为 1 到 500 字");
        var sources = new ArrayList<Map<String,Object>>();
        for (var hit : current.index.search(question,models)) {
            var p = hit.passage();
            sources.add(Map.of("id",sources.size()+1,"file",p.file(),"heading",p.heading(),"line",p.line(),
                    "text",p.text(),"bm25",hit.bm25(),"cosine",hit.cosine(),"rrf",hit.rank()));
        }
        String mode = "原文摘录";
        String answer = sources.isEmpty() ? "没有找到足够的证据，请补充错误码或导入相关手册。"
                : sources.getFirst().get("text")+" [1]";
        if (!sources.isEmpty() && !models.chat().isBlank()) {
            try {
                answer = models.answer(question,sources);
                mode = "模型回答";
            } catch (Exception ex) {
                mode = "生成失败或引用无效，已回退到原文";
            }
        }
        return Map.of("answer",answer,"mode",mode,"sources",sources);
    }

    private Object api(HttpExchange x) throws Exception {
        String path = x.getRequestURI().getPath();
        String method = x.getRequestMethod();
        if (method.equals("GET") && path.equals("/docs")) {
            var docs = current.docs.keySet().stream().map(name ->
                    Map.of("name",name,"sample",Files.exists(Path.of("examples",name)))).toList();
            return Map.of("files",docs,"search",models.embedding().isBlank() ? "BM25" : "BM25 + 向量",
                    "chat",models.chat().isBlank() ? "原文摘录" : models.chat());
        }
        if (!"1".equals(x.getRequestHeaders().getFirst("X-Runbook")))
            throw new IllegalArgumentException("缺少 X-Runbook 请求头");
        byte[] bytes = x.getRequestBody().readNBytes(65537);
        if (bytes.length > 65536) throw new IllegalArgumentException("单次请求上限 64 KiB");
        String body = new String(bytes,UTF_8);
        if (method.equals("POST") && path.equals("/ask")) return ask(body);
        if (path.startsWith("/docs/") && Set.of("PUT","DELETE").contains(method)) {
            update(path.substring(6),body,method.equals("DELETE"));
            return Map.of("ok",true);
        }
        throw new IllegalArgumentException("未知请求");
    }

    private void handle(HttpExchange x) throws IOException {
        int status = 200;
        String content;
        boolean home = x.getRequestURI().getPath().equals("/");
        try {
            String host = x.getRequestHeaders().getFirst("Host");
            if (host == null || !host.matches("(?i)(localhost|127\\.0\\.0\\.1)(:\\d+)?"))
                throw new IllegalArgumentException("仅支持本机访问");
            content = home ? Files.readString(Path.of("index.html")) : Json.encode(api(x));
        } catch (IllegalArgumentException ex) {
            status = 400;
            content = Json.encode(Map.of("error",Objects.toString(ex.getMessage(),"输入无效")));
        } catch (Exception ex) {
            status = 503;
            System.err.println("Request failed: "+ex.getClass().getSimpleName());
            content = Json.encode(Map.of("error","处理失败，请检查模型服务或数据目录"));
        }
        byte[] bytes = content.getBytes(UTF_8);
        x.getResponseHeaders().set("Content-Type",(home && status == 200 ? "text/html" : "application/json")+"; charset=utf-8");
        x.getResponseHeaders().set("Cache-Control","no-store");
        x.sendResponseHeaders(status,bytes.length);
        try (var out = x.getResponseBody()) { out.write(bytes); }
    }

    public static void main(String[] args) throws Exception {
        Main app = new Main();
        int port = Integer.parseInt(System.getenv().getOrDefault("PORT","8787"));
        var server = HttpServer.create(new InetSocketAddress(System.getenv().getOrDefault("BIND","127.0.0.1"),port),32);
        server.createContext("/",app::handle);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.start();
        System.out.println("Runbook RAG: http://127.0.0.1:"+port);
    }
}
