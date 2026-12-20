package com.instaclustr.esop.gcp;

import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.Channels;
import java.nio.channels.ReadableByteChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

import com.google.common.hash.Hasher;
import com.google.common.hash.Hashing;
import com.google.common.io.BaseEncoding;
import com.google.common.io.ByteStreams;
import com.google.common.primitives.Ints;

import com.google.cloud.WriteChannel;
import com.google.cloud.storage.Blob;
import com.google.cloud.storage.BlobId;
import com.google.cloud.storage.BlobInfo;
import com.google.cloud.storage.Storage;
import com.google.cloud.storage.StorageException;
import com.google.inject.assistedinject.Assisted;
import com.google.inject.assistedinject.AssistedInject;
import com.instaclustr.esop.gcp.GCPModule.GoogleStorageFactory;
import com.instaclustr.esop.impl.ManifestEntry;
import com.instaclustr.esop.impl.RemoteObjectReference;
import com.instaclustr.esop.impl.backup.BackupCommitLogsOperationRequest;
import com.instaclustr.esop.impl.backup.BackupOperationRequest;
import com.instaclustr.esop.impl.backup.Backuper;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static com.google.cloud.storage.Storage.PredefinedAcl.BUCKET_OWNER_FULL_CONTROL;

public class GCPBackuper extends Backuper {

    private static final Logger logger = LoggerFactory.getLogger(GCPBackuper.class);

    /**
     * Object metadata key holding the manifest hash of the file an object was uploaded from.
     */
    static final String HASH_METADATA_KEY = "esop-hash";

    private final Storage storage;

    @AssistedInject
    public GCPBackuper(final GoogleStorageFactory storageFactory,
                       @Assisted final BackupOperationRequest backupOperationRequest) {
        super(backupOperationRequest);
        this.storage = storageFactory.build();
    }

    @AssistedInject
    public GCPBackuper(final GoogleStorageFactory storageFactory,
                       @Assisted final BackupCommitLogsOperationRequest backupOperationRequest) {
        super(backupOperationRequest);
        this.storage = storageFactory.build();
    }

    @Override
    public RemoteObjectReference objectKeyToRemoteReference(final Path objectKey) throws Exception {
        return new GCPRemoteObjectReference(objectKey, objectKey.toString(), request.storageLocation.bucket);
    }

    @Override
    public RemoteObjectReference objectKeyToNodeAwareRemoteReference(final Path objectKey) {
        return new GCPRemoteObjectReference(objectKey, resolveNodeAwareRemotePath(objectKey), request.storageLocation.bucket);
    }

    @Override
    public FreshenResult freshenRemoteObject(ManifestEntry manifestEntry, final RemoteObjectReference object) throws IOException {
        final BlobId blobId = ((GCPRemoteObjectReference) object).blobId;

        try {
            final Blob blob = storage.get(blobId);
            if (blob == null) {
                return FreshenResult.UPLOAD_REQUIRED;
            }

            // An object key is derived from the SSTable's generation and Digest.crc32, so a
            // rewritten SSTable can map onto a key already in the bucket while holding
            // different bytes (seen after a table was compacted to nothing and a restart
            // numbered its SSTables from 1 again). Reusing such an object leaves the backup
            // permanently out of step with its manifest, and overwriting it would change what
            // earlier snapshots restore, so report the conflict and let the caller pick another key.
            if (!remoteMatchesLocal(manifestEntry, blob)) {
                logger.warn("Remote object {} does not match local file {}, it will be kept and the file stored under another key",
                            object.canonicalPath, manifestEntry.localFile);
                return FreshenResult.CONFLICT;
            }

            if (!request.skipRefreshing) {
                final BlobInfo.Builder targetBuilder = BlobInfo.newBuilder(blobId);
                if (manifestEntry.hash != null) {
                    // Stamp the hash while refreshing, so later backups compare by metadata
                    // instead of re-reading the local file.
                    targetBuilder.setMetadata(withHash(blob.getMetadata(), manifestEntry.hash));
                }

                final Storage.CopyRequest.Builder copyBuilder = new Storage.CopyRequest.Builder()
                    .setSource(blobId)
                    .setTarget(targetBuilder.build());

                // Only apply ACL if not using uniform bucket-level access
                if (!request.gcpUniformBucketLevelAccess) {
                    copyBuilder.setTarget(targetBuilder.build(), Storage.BlobTargetOption.predefinedAcl(BUCKET_OWNER_FULL_CONTROL));
                }

                storage.copy(copyBuilder.build());
            }

            return FreshenResult.FRESHENED;
        } catch (final StorageException e) {
            if (e.getCode() != 404) {
                throw e;
            }

            return FreshenResult.UPLOAD_REQUIRED;
        }
    }

    /**
     * Whether the remote object holds the same bytes as the local file behind the manifest entry.
     * Prefers the hash stamped on the object at upload or refresh time; for objects written before
     * that, compares size and then GCS's CRC32C against the local file. When there is nothing to
     * compare (no hash on the entry, e.g. commit logs, or no local file), it keeps the previous
     * behaviour and reuses the object.
     */
    static boolean remoteMatchesLocal(final ManifestEntry manifestEntry, final Blob blob) throws IOException {
        if (manifestEntry.hash == null) {
            return true;
        }

        final Map<String, String> metadata = blob.getMetadata();
        final String remoteHash = metadata == null ? null : metadata.get(HASH_METADATA_KEY);
        if (remoteHash != null) {
            return remoteHash.equals(manifestEntry.hash);
        }

        final Long remoteSize = blob.getSize();
        if (remoteSize != null && remoteSize != manifestEntry.size) {
            return false;
        }

        final String remoteCrc32c = blob.getCrc32c();
        if (remoteCrc32c == null || manifestEntry.localFile == null || !Files.isRegularFile(manifestEntry.localFile)) {
            return true;
        }

        return remoteCrc32c.equals(localCrc32c(manifestEntry.localFile));
    }

    /**
     * CRC32C of a local file in the form GCS reports it: base64 of the big-endian checksum.
     */
    static String localCrc32c(final Path file) throws IOException {
        final Hasher hasher = Hashing.crc32c().newHasher();
        try (final InputStream in = Files.newInputStream(file)) {
            final byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = in.read(buffer)) != -1) {
                hasher.putBytes(buffer, 0, read);
            }
        }

        return BaseEncoding.base64().encode(Ints.toByteArray(hasher.hash().asInt()));
    }

    private static Map<String, String> withHash(final Map<String, String> existing, final String hash) {
        final Map<String, String> metadata = existing == null ? new HashMap<>() : new HashMap<>(existing);
        metadata.put(HASH_METADATA_KEY, hash);
        return metadata;
    }

    @Override
    public void uploadFile(final ManifestEntry manifestEntry,
                           final InputStream localFileStream,
                           final RemoteObjectReference objectReference) throws Exception {
        final BlobId blobId = ((GCPRemoteObjectReference) objectReference).blobId;

        final BlobInfo.Builder blobInfoBuilder = BlobInfo.newBuilder(blobId);
        if (manifestEntry.hash != null) {
            blobInfoBuilder.setMetadata(withHash(null, manifestEntry.hash));
        }
        final BlobInfo blobInfo = blobInfoBuilder.build();

        // Only apply ACL if not using uniform bucket-level access
        final WriteChannel outputChannel;
        if (request.gcpUniformBucketLevelAccess) {
            outputChannel = storage.writer(blobInfo);
        } else {
            outputChannel = storage.writer(blobInfo, Storage.BlobWriteOption.predefinedAcl(BUCKET_OWNER_FULL_CONTROL));
        }
        
        try (final ReadableByteChannel inputChannel = Channels.newChannel(localFileStream)) {
            ByteStreams.copy(inputChannel, outputChannel);
        } finally {
            if (outputChannel != null) {
                outputChannel.close();
            }
        }
    }

    @Override
    public void uploadText(final String text, final RemoteObjectReference objectReference) {
        final BlobId blobId = ((GCPRemoteObjectReference) objectReference).blobId;
        final BlobInfo blobInfo = BlobInfo.newBuilder(blobId).build();
        final byte[] data = text.getBytes();
        
        // Only apply ACL if not using uniform bucket-level access
        if (request.gcpUniformBucketLevelAccess) {
            storage.create(blobInfo, data);
        } else {
            storage.create(blobInfo, data, Storage.BlobTargetOption.predefinedAcl(BUCKET_OWNER_FULL_CONTROL));
        }
    }

    @Override
    public void cleanup() {
    }
}
