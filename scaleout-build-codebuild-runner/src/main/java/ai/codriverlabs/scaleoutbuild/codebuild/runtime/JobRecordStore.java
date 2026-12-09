/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package ai.codriverlabs.scaleoutbuild.codebuild.runtime;

import ai.codriverlabs.scaleoutbuild.codebuild.JobRecord;
import java.util.List;
import java.util.Optional;

/** Persistence for the control-plane state of one run/job pair. */
public interface JobRecordStore {

    Optional<JobRecord> load(String runId, String jobId);

    void save(JobRecord record);

    /** Return every non-terminal record, following all scan pages. */
    List<JobRecord> scanNonTerminal();

    default Optional<JobRecord> get(String runId, String jobId) {
        return load(runId, jobId);
    }

    default void put(JobRecord record) {
        save(record);
    }

    default List<JobRecord> findNonTerminal() {
        return scanNonTerminal();
    }
}