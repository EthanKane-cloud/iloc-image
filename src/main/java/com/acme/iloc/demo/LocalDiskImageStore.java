package com.acme.iloc.demo;

import com.acme.iloc.model.Models.ImageStore;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicReference;

/**
 * mock profile 专用的 ImageStore：内存读写 + 成品同步落盘，方便肉眼验收擦除贴字效果。
 *
 * 生产替换为 OSS / S3 版实现即可，接口完全相同；这个实现只在验证案例里用。
 *
 * 每个案例用独立子目录（beginCase）：对象存储 key 仍然是幂等的
 * iloc/{imageId}/{sha12}/{lang}_v3.png，但磁盘路径加一层案例前缀，
 * 这样连跑 ok / skip / qc_fail / complex 不会互相覆盖，且原图一并留档便于对比。
 */
@Component
@Profile("mock")
public class LocalDiskImageStore implements ImageStore {

    private final ConcurrentMap<String, byte[]> blobs = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, String> mimes = new ConcurrentHashMap<>();
    private final List<String> published = Collections.synchronizedList(new ArrayList<>());
    private final List<String> sources = Collections.synchronizedList(new ArrayList<>());
    private final AtomicReference<String> namespace = new AtomicReference<>("default");
    private final Path root;

    public LocalDiskImageStore(@Value("${iloc.demo.out-dir:out}") String outDir) {
        this.root = Paths.get(outDir).toAbsolutePath().normalize();
    }

    /** 开启一个案例目录，并清空本次案例的产出清单。 */
    public void beginCase(String caseName) {
        namespace.set(caseName);
        published.clear();
        sources.clear();
    }

    @Override public void putSource(String id, byte[] bytes, String mime) {
        blobs.put("src:" + id, bytes);
        mimes.put(id, mime);
        String ext = mime != null && mime.contains("png") ? "png" : "jpg";
        Path file = root.resolve(namespace.get()).resolve("source").resolve(id + "." + ext);
        write(file, bytes);
        sources.add(file.toString());
    }

    @Override public byte[] getSource(String id) { return blobs.get("src:" + id); }
    @Override public String getMime(String id) { return mimes.getOrDefault(id, "image/png"); }
    @Override public byte[] fetch(String key) { return blobs.get(key); }

    @Override
    public String publish(String objectKey, byte[] bytes, String mime) {
        blobs.put(objectKey, bytes);
        Path file = safeResolve(root.resolve(namespace.get()), objectKey);
        write(file, bytes);
        published.add(file.toString());
        return objectKey;
    }

    /** 成品对外地址：本地绝对路径（file://），可直接打开看擦除重绘效果。 */
    @Override
    public String urlFor(String objectKey) {
        return safeResolve(root.resolve(namespace.get()), objectKey).toUri().toString();
    }

    /** 拒绝 ../ 路径穿越：objectKey 内含上游可控的 imageId，不能直接拼进磁盘路径。 */
    private static Path safeResolve(Path root, String relative) {
        Path base = root.toAbsolutePath().normalize();
        Path p = base.resolve(relative).normalize();
        if (!p.startsWith(base)) {
            throw new IllegalArgumentException("unsafe object key: " + relative);
        }
        return p;
    }

    public List<String> publishedFiles() {
        synchronized (published) { return List.copyOf(published); }
    }

    public List<String> sourceFiles() {
        synchronized (sources) { return List.copyOf(sources); }
    }

    /** 本次案例的目录绝对路径，可直接打开对比原图与 5 语种成品。 */
    public String outDir() { return root.resolve(namespace.get()).toString(); }

    private static void write(Path file, byte[] bytes) {
        try {
            Files.createDirectories(file.getParent());
            Files.write(file, bytes);
        } catch (IOException e) {
            throw new UncheckedIOException("cannot write demo output: " + file, e);
        }
    }
}
