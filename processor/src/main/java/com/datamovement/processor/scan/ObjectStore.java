package com.datamovement.processor.scan;

import java.io.IOException;
import java.io.InputStream;

/** Where file content is fetched from: a local folder now, S3 later. */
public interface ObjectStore {

    InputStream open(String bucket, String key, String versionId) throws IOException;
}
