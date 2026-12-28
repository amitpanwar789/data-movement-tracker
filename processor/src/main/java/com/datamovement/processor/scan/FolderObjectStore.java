package com.datamovement.processor.scan;

import com.datamovement.processor.TrackerProperties;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import org.springframework.stereotype.Component;

/** Reads OBJECTS_DIR/{bucket}/{key}/{version_id}. */
@Component
public class FolderObjectStore implements ObjectStore {

    private final Path root;

    public FolderObjectStore(TrackerProperties properties) {
        this.root = Path.of(properties.objectsDir());
    }

    @Override
    public InputStream open(String bucket, String key, String versionId) throws IOException {
        Path requested;
        try {
            requested = Path.of(root.toRealPath().toString(), bucket, key, versionId);
        } catch (InvalidPathException e) {
            throw new IOException("Invalid object path");
        }
        // toRealPath resolves ".." and symlinks. If that changes the path, the name was trying to point elsewhere.
        Path real = requested.toRealPath();
        if (!real.equals(requested)) {
            throw new IOException("Object path is outside its folder");
        }
        return Files.newInputStream(real);
    }
}
