package com.vulntriage.repository.api;

import java.util.List;
import java.util.Map;

/**
 * Read-only access to the data an ensemble experiment needs: every stored LLM verdict,
 * the manual ground-truth labels, and basic finding metadata.
 *
 * <p>Implementations must never write to the database.
 */
public interface EnsembleDataReader extends AutoCloseable {

    /**
     * One stored LLM verdict (one row of llm_results). Verdict is the raw stored text; {@code probs}
     * is the stored token-probability text ({@code "tp,fp,review"}) or null when not recorded.
     */
    record VoteRow(long resultId, long findingId, String model, String promptVersion,
                   String verdict, int confidence, String probs) {
        public VoteRow(long resultId, long findingId, String model, String promptVersion,
                       String verdict, int confidence) {
            this(resultId, findingId, model, promptVersion, verdict, confidence, null);
        }
    }

    /** One manual review. Rows must be returned oldest first (by id) so the latest wins. */
    record TruthRow(long reviewId, long findingId, String verdict) {}

    /** Metadata used for reporting only. */
    record FindingInfo(long findingId, String source, String repository) {}

    List<VoteRow> readVotes();

    List<TruthRow> readGroundTruth();

    Map<Long, FindingInfo> readFindingInfo();

    @Override
    void close();
}
