package com.vulntriage.ensemble;

import com.vulntriage.domain.enums.Verdict;

/**
 * One labelled finding with one verdict from every voter, aligned with
 * {@link EnsembleDataset#voters()}.
 */
public record EnsembleSample(long findingId, Verdict truth, Verdict[] votes, int[] confidences,
                             String source, String repository) {

    public Verdict vote(int voterIndex) {
        return votes[voterIndex];
    }
}
