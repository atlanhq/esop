package com.instaclustr.esop.gcp;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Collections;
import java.util.Map;

import com.google.cloud.storage.Blob;
import com.google.cloud.storage.BlobId;
import com.google.cloud.storage.Storage;
import com.instaclustr.esop.gcp.GCPModule.GoogleStorageFactory;
import com.instaclustr.esop.impl.ManifestEntry;
import com.instaclustr.esop.impl.StorageLocation;
import com.instaclustr.esop.impl.backup.BackupOperationRequest;
import com.instaclustr.esop.impl.backup.Backuper.FreshenResult;
import org.mockito.ArgumentCaptor;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertTrue;

public class GCPBackuperFreshenTest {

    // CRC32C check value for "123456789" is 0xE3069283; GCS reports it base64 encoded.
    private static final String CHECK_INPUT = "123456789";
    private static final String CHECK_CRC32C = "4waSgw==";

    private Path localFile;
    private Storage storage;
    private BackupOperationRequest request;

    @BeforeMethod
    public void setUp() throws Exception {
        localFile = Files.createTempFile("me-1-big-Data", ".db");
        Files.write(localFile, CHECK_INPUT.getBytes(StandardCharsets.UTF_8));

        storage = mock(Storage.class);
        request = new BackupOperationRequest();
        request.storageLocation = new StorageLocation("gcp://bucket/cluster/dc/node");
        request.gcpUniformBucketLevelAccess = true;
    }

    @AfterMethod
    public void tearDown() throws Exception {
        Files.deleteIfExists(localFile);
    }

    @Test
    public void localCrc32cMatchesGcsEncoding() throws Exception {
        assertEquals(GCPBackuper.localCrc32c(localFile), CHECK_CRC32C);
    }

    @Test
    public void entryWithoutHashKeepsReusingTheObject() throws Exception {
        assertTrue(GCPBackuper.remoteMatchesLocal(entry(null), blob(null, 999L, "AAAAAA==")));
    }

    @Test
    public void stampedHashDecides() throws Exception {
        assertTrue(GCPBackuper.remoteMatchesLocal(entry("abc"), blob(hashMetadata("abc"), null, null)));
        assertFalse(GCPBackuper.remoteMatchesLocal(entry("abc"), blob(hashMetadata("old"), null, null)));
    }

    @Test
    public void legacyObjectWithDifferentSizeIsStale() throws Exception {
        assertFalse(GCPBackuper.remoteMatchesLocal(entry("abc"), blob(null, (long) CHECK_INPUT.length() + 1, CHECK_CRC32C)));
    }

    @Test
    public void legacyObjectFallsBackToCrc32c() throws Exception {
        final long size = CHECK_INPUT.length();
        assertTrue(GCPBackuper.remoteMatchesLocal(entry("abc"), blob(null, size, CHECK_CRC32C)));
        assertFalse(GCPBackuper.remoteMatchesLocal(entry("abc"), blob(null, size, "AAAAAA==")));
    }

    @Test
    public void missingObjectNeedsUpload() throws Exception {
        when(storage.get(any(BlobId.class))).thenReturn(null);

        assertEquals(backuper().freshenRemoteObject(entry("abc"), reference()), FreshenResult.UPLOAD_REQUIRED);
        verify(storage, never()).copy(any(Storage.CopyRequest.class));
    }

    @Test
    public void objectWithOtherContentIsAConflictAndIsLeftAlone() throws Exception {
        final Blob other = blob(null, (long) CHECK_INPUT.length(), "AAAAAA==");
        when(storage.get(any(BlobId.class))).thenReturn(other);

        assertEquals(backuper().freshenRemoteObject(entry("abc"), reference()), FreshenResult.CONFLICT);
        verify(storage, never()).copy(any(Storage.CopyRequest.class));
    }

    @Test
    public void objectWithOtherStampedHashIsAConflict() throws Exception {
        when(storage.get(any(BlobId.class))).thenReturn(blob(hashMetadata("old"), null, null));

        assertEquals(backuper().freshenRemoteObject(entry("abc"), reference()), FreshenResult.CONFLICT);
        verify(storage, never()).copy(any(Storage.CopyRequest.class));
    }

    @Test
    public void matchingObjectIsRefreshedAndStampedWithItsHash() throws Exception {
        final Blob current = blob(null, (long) CHECK_INPUT.length(), CHECK_CRC32C);
        when(storage.get(any(BlobId.class))).thenReturn(current);

        assertEquals(backuper().freshenRemoteObject(entry("abc"), reference()), FreshenResult.FRESHENED);

        final ArgumentCaptor<Storage.CopyRequest> copy = ArgumentCaptor.forClass(Storage.CopyRequest.class);
        verify(storage).copy(copy.capture());
        assertEquals(copy.getValue().getTarget().getMetadata().get(GCPBackuper.HASH_METADATA_KEY), "abc");
    }

    @Test
    public void matchingObjectIsNotCopiedWhenRefreshingIsSkipped() throws Exception {
        request.skipRefreshing = true;
        when(storage.get(any(BlobId.class))).thenReturn(blob(hashMetadata("abc"), null, null));

        assertEquals(backuper().freshenRemoteObject(entry("abc"), reference()), FreshenResult.FRESHENED);
        verify(storage, never()).copy(any(Storage.CopyRequest.class));
    }

    private GCPBackuper backuper() {
        final GoogleStorageFactory factory = mock(GoogleStorageFactory.class);
        when(factory.build()).thenReturn(storage);
        return new GCPBackuper(factory, request);
    }

    private GCPRemoteObjectReference reference() {
        final Path key = Paths.get("data/ks/table/1-965831475/me-1-big-Data.db");
        return new GCPRemoteObjectReference(key, "cluster/dc/node/" + key, "bucket");
    }

    private ManifestEntry entry(final String hash) {
        return new ManifestEntry(Paths.get("data/ks/table/1-965831475/me-1-big-Data.db"),
                                 localFile,
                                 ManifestEntry.Type.FILE,
                                 0,
                                 null,
                                 hash,
                                 null);
    }

    private static Map<String, String> hashMetadata(final String hash) {
        return Collections.singletonMap(GCPBackuper.HASH_METADATA_KEY, hash);
    }

    private static Blob blob(final Map<String, String> metadata, final Long size, final String crc32c) {
        final Blob blob = mock(Blob.class);
        when(blob.getMetadata()).thenReturn(metadata);
        when(blob.getSize()).thenReturn(size);
        when(blob.getCrc32c()).thenReturn(crc32c);
        return blob;
    }
}
