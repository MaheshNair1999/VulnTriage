package com.vulntriage.ensemble;

import com.vulntriage.domain.enums.Verdict;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.StringJoiner;

/**
 * Turns an evaluated ensemble into a combined verdict for every finding the voters triaged.
 *
 * <ul>
 *   <li><b>Labelled findings</b> get the method's <i>out-of-fold</i> prediction from the
 *       cross-validation (made while that finding was held out), so evaluating the saved results
 *       against the manual labels gives the same honest numbers as the Ensemble screen.</li>
 *   <li><b>Unlabelled findings</b> get a prediction from the method fitted on <i>all</i> labelled
 *       findings.</li>
 * </ul>
 *
 * Results are stored like any LLM result with prompt version {@link #PROMPT_VERSION}, so they never
 * mix with a real prompt version's numbers and are never used as voters themselves.
 */
public final class EnsembleApplier {

    /** Prompt version written on ensemble results. */
    public static final String PROMPT_VERSION = "ensemble";

    private EnsembleApplier() {}

    /** One combined verdict. {@code scores} are indexed by {@link Verdict#ordinal()} and sum to 1. */
    public record Applied(long findingId, Verdict verdict, double[] scores, Verdict[] votes,
                          boolean labelled, String repository, String source) {

        /**
         * The method's TP score (0..1). Use it to <b>rank</b> findings (higher = more likely a real
         * vulnerability); it is not a calibrated probability: the methods give the rare TP class
         * extra weight on purpose.
         */
        public double tpScore() { return scores[Verdict.TP.ordinal()]; }

        /** How sure the method is of its own verdict, 0..100 (stored as the result's confidence). */
        public int confidence() {
            return (int) Math.max(0, Math.min(100, Math.round(scores[verdict.ordinal()] * 100)));
        }
    }

    /** Stored model name, e.g. {@code ensemble/correlation(qwen3:4b@v1.0 + qwen3:14b@v1.0)}. */
    public static String modelName(String methodName, List<Voter> voters) {
        StringJoiner j = new StringJoiner(" + ", "ensemble/" + shortName(methodName) + "(", ")");
        for (Voter v : voters) j.add(v.model() + "@" + v.promptVersion());
        return j.toString();
    }

    static String shortName(String methodName) {
        String n = methodName.toLowerCase(Locale.ROOT);
        if (n.startsWith("correlation")) return "correlation";
        if (n.startsWith("calibrated soft") || n.startsWith("soft")) return "soft";
        return n.replaceAll("[^a-z0-9]+", "-");
    }

    /**
     * @param result     an analysis of the same voters (its CV predictions are reused for labelled findings)
     * @param methodName name of an ENSEMBLE method in {@code result}
     * @param candidates findings with a vote from every voter, in the same voter order
     *                   (see {@link EnsembleDataset#completeVoteSamples}); for methods that need token
     *                   probabilities, findings without them are skipped
     */
    public static List<Applied> apply(EnsembleAnalysis.Result result, String methodName,
                                      List<EnsembleSample> candidates) {
        EnsembleAnalysis.MethodResult mr = result.method(methodName);
        if (mr.spec().kind() != MethodSpec.Kind.ENSEMBLE) {
            throw new IllegalArgumentException(methodName + " is not an ensemble method");
        }
        int voterCount = result.dataset().voters().size();
        if (mr.spec().needsProbabilities()) {
            // soft voting reads token probabilities: findings without them cannot be scored
            candidates = candidates.stream().filter(EnsembleSample::hasProbs).toList();
        }

        Map<Long, Integer> labelledIndex = new HashMap<>();
        List<EnsembleSample> labelled = result.dataset().samples();
        for (int i = 0; i < labelled.size(); i++) labelledIndex.put(labelled.get(i).findingId(), i);

        EnsembleMethod fitted = mr.spec().factory().get();
        fitted.fit(labelled);

        List<Applied> out = new ArrayList<>(candidates.size());
        for (EnsembleSample c : candidates) {
            if (c.votes().length != voterCount) {
                throw new IllegalArgumentException("Finding " + c.findingId() + " has " + c.votes().length
                    + " votes, expected " + voterCount);
            }
            Integer idx = labelledIndex.get(c.findingId());
            Prediction p = idx != null ? mr.predictions()[idx] : fitted.predict(c);
            out.add(new Applied(c.findingId(), p.verdict(), p.scores().clone(), c.votes().clone(),
                idx != null, c.repository(), c.source()));
        }
        return out;
    }

    /** Human-readable explanation stored as the result's reasoning. */
    public static String reasoning(Applied a, List<Voter> voters, String methodName, int labelledCount) {
        StringBuilder sb = new StringBuilder();
        sb.append(String.format(Locale.ROOT, "TP score %.2f (for ranking, not a probability). ", a.tpScore()));
        sb.append("Votes: ");
        for (int i = 0; i < voters.size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append(voters.get(i).model()).append('@').append(voters.get(i).promptVersion())
              .append(" = ").append(a.votes()[i].name());
        }
        sb.append(". Combined by ").append(methodName).append(String.format(Locale.ROOT,
            " (scores TP %.2f, FP %.2f, REVIEW %.2f), weights learned from %d manually labelled findings.",
            a.scores()[Verdict.TP.ordinal()], a.scores()[Verdict.FP.ordinal()],
            a.scores()[Verdict.REVIEW.ordinal()], labelledCount));
        if (a.labelled()) {
            sb.append(" This finding is labelled: the verdict is the cross-validation prediction made while it "
                + "was held out, so it was not used to learn its own verdict.");
        }
        return sb.toString();
    }
}
