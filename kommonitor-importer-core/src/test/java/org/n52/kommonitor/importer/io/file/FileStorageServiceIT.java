package org.n52.kommonitor.importer.io.file;

import java.io.IOException;
import java.nio.file.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import static org.junit.jupiter.api.Assertions.*;

class FileStorageServiceIT {
    @TempDir Path directory;
    private FileStorageService storage;
    @BeforeEach void initialize() throws IOException {
        storage = new FileStorageService();
        storage.setFileStorageLocation(directory.toString());
        storage.afterPropertiesSet();
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setUserPrincipal(() -> "alice");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
    }
    @AfterEach void resetRequest() { RequestContextHolder.resetRequestAttributes(); }
    private MockMultipartFile upload(String name) { return new MockMultipartFile("file", name, "text/xml", "test content".getBytes()); }
    @Test void storageReturnsHandleAndMetadata() throws Exception {
        String name = storage.store(upload("original.xml"), "display.xml");
        assertEquals("display.xml", name);
        assertTrue(storage.get(name).exists());
        assertEquals("text/xml", storage.getMetadata(FileStorageService.META_MIMETYPE, storage.get(name)));
        assertThrows(IOException.class, () -> storage.getMetadata("missing", storage.get(name)));
        storage.delete(name);
        assertFalse(storage.get(name).exists());
    }
    @Test void storageUsesOriginalNameAndOwnerScopedListing() throws Exception {
        String own = storage.store(upload("original.xml"), null);
        String other = storage.storeOwned(upload("other.xml"), null, "bob");
        assertTrue(own.endsWith(".xml"));
        assertEquals(java.util.List.of(own), storage.getAll().stream().map(java.io.File::getName).toList());
        assertFalse(storage.get(other).exists());
        storage.clearStorage();
        assertFalse(storage.get(own).exists());
        assertTrue(storage.getOwned(other, "bob").exists());
    }
    @Test void missingFilesCannotBeDeleted() {
        assertThrows(IOException.class, () -> storage.delete("missing.xml"));
    }
    @Test void storageRetainsLegacyBehaviorWithoutRequest() {
        RequestContextHolder.resetRequestAttributes();
        assertDoesNotThrow(() -> storage.store(upload("original.xml"), null));
    }
}
