package com.vulntriage.ensemble;

import com.vulntriage.domain.enums.Verdict;

/**
 * One labelled finding with one verdict from every voter, aligned with
 * {@link EnsembleDataset#voters()}.
 */
public record EnsembleSample(long findingId, Verdict truth, Verdict[] votes, int[] confidences,
                             String source, String repository, double[][] probs) {

    /** Sample without token probabilities. */
    public EnsembleSample(long findingId, Verdict truth, Verdict[] votes, int[] confidences,
                          String source, String repository) {
        this(findingId, truth, votes, confidences, source, repository, null);
    }

    /**
     * True if every voter's real probability per verdict is known for this finding;
     * {@link #probs()}{@code [voter][verdict ordinal]}.
     */
    public boolean hasProbs() {
        return probs != null;
    }

    public Verdict vote(int voterIndex) {
        return votes[voterIndex];
    }
}
