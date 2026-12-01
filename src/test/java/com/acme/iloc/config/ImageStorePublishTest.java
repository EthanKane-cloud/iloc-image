package com.acme.iloc.config;

import com.acme.iloc.demo.LocalDiskImageStore;
import com.acme.iloc.model.Models.ImageStore;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import static org.junit.jupiter.api.Assertions.*;

/** 本地发布回归：成品落盘、file:// URL、路径穿越防护、开关关闭时的行为。 */
class ImageStorePublishTest {

    @Test
    void publishWritesPngUnderRootAndReturnsOpenableFileUrl() throws Exception {
        Path root = Files.createTempDirectory("iloc-publish-");
        ImageStore store = new AgentConfig.InMemoryImageStore(root, true);
        byte[] png = "fake-png-bytes".getBytes(StandardCharsets.UTF_8);
        String key = "iloc/im_0/abc123def456/en_v3.png";

        assertEquals(key, store.publish(key, png, "image/png"));

        String url = store.urlFor(key);
        assertTrue(url.startsWith("file:"), url);
        Path written = Paths.get(URI.create(url));
        assertTrue(Files.exists(written), url);
        assertArrayEquals(png, Files.readAllBytes(written));
        assertTrue(written.startsWith(root.toAbsolutePath().normalize()), url);
    }

    @Test
    void rejectsObjectKeyWithPathTraversal() throws Exception {
        Path root = Files.createTempDirectory("iloc-publish-");
        ImageStore store = new AgentConfig.InMemoryImageStore(root, true);
        assertThrows(IllegalArgumentException.class,
                () -> store.publish("../../escape.png", new byte[]{1}, "image/png"));
    }

    @Test
    void localDisabledFallsBackToPlaceholderUrl() throws Exception {
        Path root = Files.createTempDirectory("iloc-publish-");
        ImageStore store = new AgentConfig.InMemoryImageStore(root, false);
        String key = "iloc/im_0/abc/en_v3.png";
        store.publish(key, new byte[]{1}, "image/png");
        assertEquals("https://cdn.example.com/" + key, store.urlFor(key));
        assertFalse(Files.exists(root.resolve(key)));
    }

    @Test
    void mockDiskStoreAlsoReturnsOpenableFileUrl() throws Exception {
        Path root = Files.createTempDirectory("iloc-mock-publish-");
        LocalDiskImageStore store = new LocalDiskImageStore(root.toString());
        store.beginCase("case-ok-abc123");
        String key = "iloc/demo_main/abc123/en_v3.png";
        byte[] png = "png".getBytes(StandardCharsets.UTF_8);
        store.publish(key, png, "image/png");

        String url = store.urlFor(key);
        assertTrue(url.startsWith("file:"), url);
        Path written = Paths.get(URI.create(url));
        assertTrue(Files.exists(written), url);
        assertArrayEquals(png, Files.readAllBytes(written));
        assertTrue(written.startsWith(root.resolve("case-ok-abc123")), url);
    }

    @Test
    void putSourceAlsoArchivesOriginal() throws Exception {
        Path root = Files.createTempDirectory("iloc-publish-");
        AgentConfig.InMemoryImageStore store = new AgentConfig.InMemoryImageStore(root, true);
        byte[] src = "source".getBytes(StandardCharsets.UTF_8);
        store.putSource("im_0", src, "image/png");
        Path archived = root.resolve("source").resolve("im_0.png");
        assertTrue(Files.exists(archived));
        assertArrayEquals(src, Files.readAllBytes(archived));
        assertEquals("image/png", store.getMime("im_0"));
    }
}
