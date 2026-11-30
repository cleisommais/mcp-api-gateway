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

    default com.prreview.domain.model.PinnedLineProof uniqueLineAtCommit(
            String sha, String path, int line, int originalLine, String literal, String evidence)
            throws Exception {
        throw new java.io.IOException("Pinned line proofs are unavailable");
    }

    default com.prreview.domain.model.PinnedLineMatches findLinesAtCommit(
            String sha, String path, java.util.List<String> literals) throws Exception {
        throw new java.io.IOException("Pinned line search is unavailable");
    }

    default com.prreview.domain.model.PinnedTreeMatches searchTreeAtCommit(
            String sha, java.util.List<String> literals) throws Exception {
        throw new java.io.IOException("Pinned tree search is unavailable");
    }

    boolean isCurrent(ChangeSnapshot snapshot) throws Exception;

    @Override
    void close();
}
