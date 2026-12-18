package cn.paperly.files;

import io.minio.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import java.io.*;
import java.nio.file.*;

/** Private immutable objects. Keys are generated on the server and never returned to clients. */
@Component
public class PrivateStorage {
    private final Path root;
    private final MinioClient minio;
    private final String bucket;
    public PrivateStorage(@Value("${paperly.storage.mode:local}") String mode,
                          @Value("${paperly.storage.directory:.work/files}") String directory,
                          @Value("${paperly.storage.endpoint:http://127.0.0.1:59000}") String endpoint,
                          @Value("${paperly.storage.access-key:paperly_local}") String accessKey,
                          @Value("${paperly.storage.secret-key:paperly_local_secret}") String secretKey,
                          @Value("${paperly.storage.bucket:paperly}") String bucket) {
        if (!mode.equals("local") && !mode.equals("minio")) throw new IllegalArgumentException("Unknown storage mode");
        this.root = Path.of(directory).toAbsolutePath().normalize(); this.bucket = bucket;
        this.minio = mode.equals("minio") ? MinioClient.builder().endpoint(endpoint).credentials(accessKey, secretKey).build() : null;
        if (minio != null) minio.setTimeout(5_000, 60_000, 60_000);
    }
    private Path path(String key) {
        if (!key.matches("[a-f0-9-]{36}")) throw new IllegalArgumentException("Invalid object key");
        return root.resolve(key);
    }
    public void put(String key, Path source) throws Exception {
        path(key);
        if (minio == null) {
            Files.createDirectories(root);
            // File names are UUIDs; move completed copies into place so readers never see partial writes.
            Path tmp = temporaryPath(key);
            try { Files.copy(source, tmp); Files.move(tmp, path(key)); }
            finally { Files.deleteIfExists(tmp); }
        } else {
            if (!minio.bucketExists(BucketExistsArgs.builder().bucket(bucket).build())) {
                try { minio.makeBucket(MakeBucketArgs.builder().bucket(bucket).build()); }
                catch (Exception e) { if (!minio.bucketExists(BucketExistsArgs.builder().bucket(bucket).build())) throw e; }
            }
            minio.uploadObject(UploadObjectArgs.builder().bucket(bucket).object(key).filename(source.toString()).build());
        }
    }
    public long size(String key) throws Exception {
        Path local = path(key);
        return minio == null ? Files.size(local) :
                minio.statObject(StatObjectArgs.builder().bucket(bucket).object(key).build()).size();
    }

    public InputStream open(String key) throws IOException {
        path(key);
        try { return minio == null ? Files.newInputStream(path(key)) : minio.getObject(GetObjectArgs.builder().bucket(bucket).object(key).build()); }
        catch (Exception e) { throw new IOException("Private object unavailable", e); }
    }

    public void remove(String key) throws Exception {
        Path local = path(key);
        if (minio == null) {
            Files.deleteIfExists(temporaryPath(key));
            Files.deleteIfExists(local);
        } else minio.removeObject(RemoveObjectArgs.builder().bucket(bucket).object(key).build());
    }

    private Path temporaryPath(String key) { return root.resolve(".upload-" + key + ".tmp"); }
}
