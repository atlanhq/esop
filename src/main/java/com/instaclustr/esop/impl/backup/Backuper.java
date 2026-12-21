package com.instaclustr.esop.impl.backup;

import java.io.InputStream;
import java.nio.file.Path;

import com.instaclustr.esop.impl.ManifestEntry;
import com.instaclustr.esop.impl.RemoteObjectReference;
import com.instaclustr.esop.impl.StorageInteractor;
import com.instaclustr.esop.impl.retry.Retrier;
import com.instaclustr.esop.impl.retry.RetrierFactory;

public abstract class Backuper extends StorageInteractor {

    protected final BaseBackupOperationRequest request;
    protected final Retrier retrier;

    protected Backuper(final BaseBackupOperationRequest request) {
        super(request.storageLocation);
        this.request = request;
        this.retrier = RetrierFactory.getRetrier(request.retry);
    }

    public enum FreshenResult {
        FRESHENED,
        UPLOAD_REQUIRED,
        /**
         * An object exists under the key but holds different bytes from the local file. It must not
         * be overwritten, since manifests of earlier snapshots may still point at it; the file goes
         * under {@link #conflictFreeObjectKey(ManifestEntry)} instead.
         */
        CONFLICT
    }

    /**
     * The key a file is uploaded under when its usual key is taken by an object with different
     * content: the same key with the {@code <generation>-<digest>} directory suffixed by the start of
     * the file's hash, e.g. {@code data/ks/table-id/1-965831475-18e78a813852/me-1-big-Data.db}.
     * Restore maps a key to a local path by dropping that directory and keeping the file name, so a
     * file stored here restores to the same place. It is derived from the content, so the next
     * backup of the same file finds and reuses it rather than uploading again.
     */
    public static Path conflictFreeObjectKey(final ManifestEntry manifestEntry) {
        if (manifestEntry.hash == null || manifestEntry.hash.isEmpty()) {
            throw new IllegalStateException("Cannot derive a conflict-free key without a hash for " + manifestEntry.objectKey);
        }

        final Path objectKey = manifestEntry.objectKey;
        final Path sstableDir = objectKey.getParent();
        final String suffix = manifestEntry.hash.substring(0, Math.min(CONFLICT_SUFFIX_LENGTH, manifestEntry.hash.length()));

        return sstableDir.resolveSibling(sstableDir.getFileName() + "-" + suffix).resolve(objectKey.getFileName());
    }

    static final int CONFLICT_SUFFIX_LENGTH = 12;

    public abstract FreshenResult freshenRemoteObject(ManifestEntry manifestEntry, final RemoteObjectReference object) throws Exception;

    public abstract void uploadFile(final ManifestEntry manifestEntry,
                                    final InputStream localFileStream,
                                    final RemoteObjectReference objectReference) throws Exception;

    public abstract void uploadText(final String text, final RemoteObjectReference objectReference) throws Exception;

    public void uploadEncryptedFile(final ManifestEntry manifestEntry,
                                    final InputStream localFileStream,
                                    final RemoteObjectReference objectReference) throws Exception {
        uploadFile(manifestEntry, localFileStream, objectReference);
    }

    public void uploadEncryptedText(final String plainText, final RemoteObjectReference objectReference) throws Exception {
        uploadText(plainText, objectReference);
    }
}
