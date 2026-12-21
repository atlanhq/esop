package com.instaclustr.esop.backup;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import com.instaclustr.esop.impl.AbstractTracker.Unit.State;
import com.instaclustr.esop.impl.ManifestEntry;
import com.instaclustr.esop.impl.RemoteObjectReference;
import com.instaclustr.esop.impl.StorageLocation;
import com.instaclustr.esop.impl.backup.BackupOperationRequest;
import com.instaclustr.esop.impl.backup.Backuper;
import com.instaclustr.esop.impl.backup.UploadTracker.UploadUnit;
import com.instaclustr.esop.impl.hash.HashSpec;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertTrue;

public class UploadUnitConflictTest {

    private static final Path KEY = Paths.get("data/system_schema/aggregates-924c55872e3a345bb10c12f37c1ba895/1-965831475/me-1-big-Data.db");
    private static final String LOCAL_HASH = "18e78a813852317e265df421155046fdfe17d630aa68697d5f1b2fa3d8372564";
    private static final String OTHER_HASH = "ec9d3621b797776c9596978b3abb899c0ce4110349ec84e2f7ee8fe8b2dda37f";
    private static final Path CONFLICT_FREE_KEY = Paths.get("data/system_schema/aggregates-924c55872e3a345bb10c12f37c1ba895/1-965831475-18e78a813852/me-1-big-Data.db");

    private Path localFile;
    private FakeBackuper backuper;

    @BeforeMethod
    public void setUp() throws Exception {
        localFile = Files.createTempFile("me-1-big-Data", ".db");
        Files.write(localFile, "data".getBytes(StandardCharsets.UTF_8));

        final BackupOperationRequest request = new BackupOperationRequest();
        request.storageLocation = new StorageLocation("gcp://bucket/cluster/dc/node");
        backuper = new FakeBackuper(request);
    }

    @AfterMethod
    public void tearDown() throws Exception {
        Files.deleteIfExists(localFile);
    }

    @Test
    public void conflictFreeKeyKeepsDepthAndFileName() {
        final Path key = Backuper.conflictFreeObjectKey(entry());

        assertEquals(key, CONFLICT_FREE_KEY);
        assertEquals(key.getNameCount(), KEY.getNameCount());
        assertEquals(key.getFileName(), KEY.getFileName());
    }

    @Test
    public void freeKeyIsUploadedAsBefore() throws Exception {
        final ManifestEntry entry = entry();

        final UploadUnit unit = run(entry);

        assertEquals(unit.getState(), State.FINISHED);
        assertEquals(entry.objectKey, KEY);
        assertEquals(backuper.uploaded, list(KEY));
    }

    @Test
    public void conflictingObjectIsKeptAndFileGoesUnderItsOwnKey() throws Exception {
        backuper.objects.put(KEY.toString(), OTHER_HASH);
        final ManifestEntry entry = entry();

        final UploadUnit unit = run(entry);

        assertEquals(unit.getState(), State.FINISHED);
        assertEquals(entry.objectKey, CONFLICT_FREE_KEY, "the manifest must record where the file went");
        assertEquals(backuper.objects.get(KEY.toString()), OTHER_HASH, "the existing object must not be overwritten");
        assertEquals(backuper.uploaded, list(CONFLICT_FREE_KEY));
    }

    @Test
    public void nextBackupReusesTheConflictFreeObject() throws Exception {
        backuper.objects.put(KEY.toString(), OTHER_HASH);
        backuper.objects.put(CONFLICT_FREE_KEY.toString(), LOCAL_HASH);
        final ManifestEntry entry = entry();

        final UploadUnit unit = run(entry);

        assertEquals(unit.getState(), State.FINISHED);
        assertEquals(entry.objectKey, CONFLICT_FREE_KEY);
        assertTrue(backuper.uploaded.isEmpty(), "nothing should be uploaded again");
    }

    @Test
    public void conflictOnBothKeysFailsTheUnit() throws Exception {
        backuper.objects.put(KEY.toString(), OTHER_HASH);
        backuper.objects.put(CONFLICT_FREE_KEY.toString(), OTHER_HASH);

        final UploadUnit unit = run(entry());

        assertEquals(unit.getState(), State.FAILED);
        assertTrue(backuper.uploaded.isEmpty());
    }

    private UploadUnit run(final ManifestEntry entry) throws Exception {
        final UploadUnit unit = new UploadUnit(backuper, entry, new AtomicBoolean(false), "snapshot", new HashSpec());
        unit.call();
        return unit;
    }

    private ManifestEntry entry() {
        return new ManifestEntry(KEY, localFile, ManifestEntry.Type.FILE, 0, null, LOCAL_HASH, null);
    }

    private static List<String> list(final Path key) {
        final List<String> keys = new ArrayList<>();
        keys.add(key.toString());
        return keys;
    }

    /**
     * Holds objects as key -> hash of the content they were uploaded from.
     */
    private static final class FakeBackuper extends Backuper {

        final Map<String, String> objects = new HashMap<>();
        final List<String> uploaded = new ArrayList<>();

        FakeBackuper(final BackupOperationRequest request) {
            super(request);
        }

        @Override
        public RemoteObjectReference objectKeyToRemoteReference(final Path objectKey) {
            return reference(objectKey);
        }

        @Override
        public RemoteObjectReference objectKeyToNodeAwareRemoteReference(final Path objectKey) {
            return reference(objectKey);
        }

        @Override
        public FreshenResult freshenRemoteObject(final ManifestEntry manifestEntry, final RemoteObjectReference object) {
            final String hash = objects.get(object.canonicalPath);
            if (hash == null) {
                return FreshenResult.UPLOAD_REQUIRED;
            }
            return hash.equals(manifestEntry.hash) ? FreshenResult.FRESHENED : FreshenResult.CONFLICT;
        }

        @Override
        public void uploadFile(final ManifestEntry manifestEntry, final InputStream localFileStream, final RemoteObjectReference objectReference) {
            objects.put(objectReference.canonicalPath, manifestEntry.hash);
            uploaded.add(objectReference.canonicalPath);
        }

        @Override
        public void uploadText(final String text, final RemoteObjectReference objectReference) {
        }

        @Override
        protected void cleanup() {
        }

        private static RemoteObjectReference reference(final Path objectKey) {
            return new RemoteObjectReference(objectKey, objectKey.toString()) {
                @Override
                public Path getObjectKey() {
                    return objectKey;
                }
            };
        }
    }
}
