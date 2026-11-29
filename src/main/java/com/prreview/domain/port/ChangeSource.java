package com.prreview.domain.port;

import com.prreview.domain.model.ChangeSnapshot;
import com.prreview.domain.model.PinnedFileExcerpt;

public interface ChangeSource extends AutoCloseable {
    ChangeSnapshot snapshot() throws Exception;

    String fileAtCommit(String sha, String path) throws Exception;

    default PinnedFileExcerpt excerptAtCommit(String sha, String path, int line, int radius)
            throws Exception {
        throw new java.io.IOException("Pinned file excerpts are unavailable");
    }

    boolean isCurrent(ChangeSnapshot snapshot) throws Exception;

    @Override
    void close();
}
