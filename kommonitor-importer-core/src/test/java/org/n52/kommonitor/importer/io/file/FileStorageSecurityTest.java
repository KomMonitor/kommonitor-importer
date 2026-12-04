package org.n52.kommonitor.importer.io.file;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.FileTime;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class FileStorageSecurityTest {
    @TempDir Path directory;
    private FileStorageService storage;

    @BeforeEach void setup() throws IOException {
        storage = new FileStorageService();
        storage.setFileStorageLocation(directory.toString());
        storage.afterPropertiesSet();
    }

    private MockMultipartFile upload(byte value) {
        return new MockMultipartFile("file", "test.csv", "text/csv", new byte[]{value});
    }

    private String releaseName() { return "analysis-" + UUID.randomUUID() + ".csv"; }

    @Test void upgradePreservesFlatFilesAndOpensBothStorageDirectories() throws Exception {
        Path root = Files.createDirectory(directory.resolve("old-storage"));
        Files.writeString(root.resolve("uploads"), "old upload");
        Files.writeString(root.resolve("releases"), "old release");
        Files.writeString(root.resolve("table.csv"), "old table");
        storage.setFileStorageLocation(root.toString());
        storage.afterPropertiesSet();

        assertTrue(Files.isDirectory(root.resolve("uploads")), "uploads must be a directory after startup");
        assertTrue(Files.isDirectory(root.resolve("releases")), "releases must be a directory after startup");
        Path backup;
        try (var backups = Files.newDirectoryStream(root, "legacy-*")) {
            backup = backups.iterator().next();
        }
        assertEquals("old upload", Files.readString(backup.resolve("uploads")));
        assertEquals("old release", Files.readString(backup.resolve("releases")));
        assertEquals("old table", Files.readString(root.resolve("table.csv")));
        assertTrue(storage.getAll().isEmpty());
        for (String name : java.util.List.of("uploads", "releases", "table.csv")) {
            assertThrows(NoSuchFileException.class, () -> storage.openOwned(name, "alice"));
        }
        String uploaded = storage.storeOwned(upload((byte) 1), "uploads", "alice");
        String released = storage.release(upload((byte) 2), releaseName(), "alice");
        storage.afterPropertiesSet();
        assertArrayEquals(new byte[]{1}, Files.readAllBytes(storage.getOwned(uploaded, "alice").toPath()));
        assertArrayEquals(new byte[]{2}, Files.readAllBytes(storage.getOwned(released, "alice").toPath()));
    }

    @Test void startupRejectsLinkedStorageDirectory() throws Exception {
        Path root = Files.createDirectory(directory.resolve("linked-storage"));
        Path releases = root.resolve("releases");
        Files.createSymbolicLink(releases, directory);
        storage.setFileStorageLocation(root.toString());

        IOException error = assertThrows(IOException.class, storage::afterPropertiesSet);
        assertTrue(error.getMessage().contains(releases.toString()), error::getMessage);
        assertTrue(Files.isSymbolicLink(releases));
    }

    @Test void ordinaryUploadsWithTheSameNameAreIndependentAndDoNotExpire() throws Exception {
        String name = storage.storeOwned(upload((byte) 1), null, "alice");
        assertEquals("test.csv", name);
        assertFalse(storage.getOwned(name, "bob").isFile());
        assertEquals(name, storage.storeOwned(upload((byte) 2), null, "bob"));
        Path bob = storage.getOwned(name, "bob").toPath();
        Files.setLastModifiedTime(bob, FileTime.fromMillis(0));
        storage.cleanupReleases();
        assertArrayEquals(new byte[]{1}, Files.readAllBytes(storage.getOwned(name, "alice").toPath()));
        assertArrayEquals(new byte[]{2}, Files.readAllBytes(bob));
    }

    @Test void rejectsTraversal() {
        assertThrows(IOException.class, () -> storage.storeOwned(upload((byte) 1), "../outside.csv", "alice"));
    }

    @Test void rejectsSymlink() throws Exception {
        String name = storage.storeOwned(upload((byte) 1), null, "alice");
        Path file = storage.getOwned(name, "alice").toPath();
        Files.delete(file);
        try { Files.createSymbolicLink(file, directory.resolve("outside")); }
        catch (FileSystemException denied) { Assumptions.assumeTrue(false, "Symlink creation unavailable on this host"); }
        assertThrows(IOException.class, () -> storage.getOwned(name, "alice"));
    }

    @Test void expiryBlocksNewImportsAndKeepsQuotaUntilLastReaderFinishes() throws Exception {
        storage.setMaxReleasedFiles(1);
        String name = storage.release(upload((byte) 1), releaseName(), "alice");
        Path path = storage.getOwned(name, "alice").toPath();
        try (var first = storage.openOwned(name, "alice")) {
            try (var second = storage.openOwned(name, "alice")) {
                Files.setLastModifiedTime(path, FileTime.fromMillis(0));
                storage.cleanupReleases();
                assertThrows(NoSuchFileException.class, () -> storage.openOwned(name, "alice"));
                assertArrayEquals(new byte[]{1}, Files.readAllBytes(second.getData().toPath()));
            }
            storage.cleanupReleases();
            assertTrue(first.getData().isFile());
            assertEquals(429, assertThrows(ResponseStatusException.class,
                    () -> storage.release(upload((byte) 2), releaseName(), "bob")).getStatusCode().value());
        }
        storage.cleanupReleases();
        assertFalse(Files.exists(path));
        assertNotNull(storage.release(upload((byte) 2), releaseName(), "bob"));
    }

    @Test void unfinishedWritesAreCountedButCannotBeReadOrReaped() throws Exception {
        storage.setMaxReleasedFiles(1);
        var entered = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var file = spy(upload((byte) 1));
        doAnswer(call -> {
            entered.countDown();
            assertTrue(resume.await(5, TimeUnit.SECONDS));
            return call.callRealMethod();
        }).when(file).getInputStream();
        var executor = Executors.newSingleThreadExecutor();
        String name = releaseName();
        try {
            var pending = executor.submit(() -> storage.release(file, name, "alice"));
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            storage.cleanupReleases();
            assertThrows(NoSuchFileException.class, () -> storage.openOwned(name, "alice"));
            assertEquals(429, assertThrows(ResponseStatusException.class,
                    () -> storage.release(upload((byte) 2), releaseName(), "bob")).getStatusCode().value());
            resume.countDown();
            assertEquals(name, pending.get(5, TimeUnit.SECONDS));
            assertArrayEquals(new byte[]{1}, Files.readAllBytes(storage.getOwned(name, "alice").toPath()));
        } finally {
            resume.countDown();
            executor.shutdownNow();
        }
    }

    @Test void cleanupAfterRestartRemovesExpiredReleasesAndAbandonedWrites() throws Exception {
        String name = storage.release(upload((byte) 1), releaseName(), "alice");
        Path path = storage.getOwned(name, "alice").toPath();
        Files.setLastModifiedTime(path, FileTime.fromMillis(0));
        Path part = Files.createFile(path.resolveSibling(".release-" + releaseName() + ".part"));
        var restarted = new FileStorageService();
        restarted.setFileStorageLocation(directory.toString());
        restarted.afterPropertiesSet();
        restarted.cleanupReleases();
        assertFalse(Files.exists(path));
        assertFalse(Files.exists(part));
    }
}
