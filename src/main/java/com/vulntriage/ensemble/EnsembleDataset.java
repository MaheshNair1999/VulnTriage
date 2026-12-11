package com.vulntriage.ensemble;

import com.vulntriage.domain.LlmResult;
import com.vulntriage.domain.enums.Verdict;
import com.vulntriage.repository.api.EnsembleDataReader.FindingInfo;
import com.vulntriage.repository.api.EnsembleDataReader.TruthRow;
import com.vulntriage.repository.api.EnsembleDataReader.VoteRow;

import java.util.*;
import java.util.function.Predicate;

/**
 * The labelled findings every selected voter has triaged ("complete cases"), plus
 * bookkeeping that explains what was left out and why.
 *
 * <p>Rules:
 * <ul>
 *   <li>Ground truth is the manual review; if a finding was reviewed twice the latest review wins.</li>
 *   <li>If a voter triaged a finding more than once, its latest result (highest id) is used.</li>
 *   <li>A labelled finding is used only if every selected voter has a verdict for it, so all
 *       methods are compared on exactly the same findings.</li>
 *   <li>Rows whose verdict is not TP/FP/REVIEW are skipped and counted.</li>
 *   <li>Results from the mock strategy are ignored unless explicitly included.</li>
 *   <li>Results written by {@link EnsembleApplier} (prompt version {@code ensemble}) are never voters:
 *       an ensemble must not vote on its own output.</li>
 * </ul>
 */
public final class EnsembleDataset {

    private final List<Voter> voters;
    private final List<EnsembleSample> samples;
    private final Map<Voter, Integer> labelledCoverage;
    private final int labelledFindings;
    private final int excludedIncomplete;
    private final int skippedInvalidRows;
    private final List<Voter> availableVoters;

    private EnsembleDataset(List<Voter> voters, List<EnsembleSample> samples, Map<Voter, Integer> labelledCoverage,
                            int labelledFindings, int excludedIncomplete, int skippedInvalidRows,
                            List<Voter> availableVoters) {
        this.voters = List.copyOf(voters);
        this.samples = List.copyOf(samples);
        this.labelledCoverage = Collections.unmodifiableMap(new LinkedHashMap<>(labelledCoverage));
        this.labelledFindings = labelledFindings;
        this.excludedIncomplete = excludedIncomplete;
        this.skippedInvalidRows = skippedInvalidRows;
        this.availableVoters = List.copyOf(availableVoters);
    }

    /** Selected voters, in column order of {@link EnsembleSample#votes()}. */
    public List<Voter> voters() { return voters; }

    /** Complete cases, ordered by finding id. */
    public List<EnsembleSample> samples() { return samples; }

    /** For each selected voter: how many labelled findings it has a verdict for. */
    public Map<Voter, Integer> labelledCoverage() { return labelledCoverage; }

    /** Complete cases for which every voter's token probabilities were recorded. */
    public int samplesWithProbs() {
        int n = 0;
        for (EnsembleSample s : samples) if (s.hasProbs()) n++;
        return n;
    }

    /**
     * True when soft voting is possible: there are samples and every one has token probabilities
     * from every voter. (All-or-nothing keeps every method on exactly the same findings.)
     */
    public boolean hasProbabilities() {
        return !samples.isEmpty() && samplesWithProbs() == samples.size();
    }

    /** Findings with a valid manual label. */
    public int labelledFindings() { return labelledFindings; }

    /** Labelled findings left out because at least one selected voter has no verdict for them. */
    public int excludedIncomplete() { return excludedIncomplete; }

    /** Stored rows ignored because their verdict text was not TP/FP/REVIEW. */
    public int skippedInvalidRows() { return skippedInvalidRows; }

    /** Every voter found in the database (before filtering), for help messages. */
    public List<Voter> availableVoters() { return availableVoters; }

    public int classCount(Verdict v) {
        int n = 0;
        for (EnsembleSample s : samples) if (s.truth() == v) n++;
        return n;
    }

    public static EnsembleDataset build(List<VoteRow> votes, List<TruthRow> truths,
                                        Map<Long, FindingInfo> info, Predicate<Voter> voterFilter,
                                        boolean includeMock) {
        int invalid = 0;

        // Ground truth: latest review per finding (rows arrive oldest first)
        Map<Long, Verdict> truth = new TreeMap<>();
        for (TruthRow t : truths) {
            Optional<Verdict> v = parseVerdict(t.verdict());
            if (v.isEmpty()) { invalid++; continue; }
            truth.put(t.findingId(), v.get());
        }

        // Latest vote per (voter, finding)
        Map<Voter, Map<Long, VoteRow>> byVoter = new TreeMap<>();
        Set<Voter> available = new TreeSet<>();
        for (VoteRow r : votes) {
            if (r.model() == null || r.promptVersion() == null) { invalid++; continue; }
            if (parseVerdict(r.verdict()).isEmpty()) { invalid++; continue; }
            Voter voter = new Voter(r.model(), r.promptVersion());
            if (!includeMock && isMock(voter)) continue;
            if (isEnsembleOutput(voter)) continue;
            available.add(voter);
            if (!voterFilter.test(voter)) continue;
            byVoter.computeIfAbsent(voter, k -> new HashMap<>())
                   .merge(r.findingId(), r, (a, b) -> a.resultId() >= b.resultId() ? a : b);
        }

        List<Voter> voters = new ArrayList<>(byVoter.keySet());
        Map<Voter, Integer> coverage = new LinkedHashMap<>();
        for (Voter v : voters) {
            int c = 0;
            for (Long id : byVoter.get(v).keySet()) if (truth.containsKey(id)) c++;
            coverage.put(v, c);
        }

        List<EnsembleSample> samples = new ArrayList<>();
        int excluded = 0;
        if (!voters.isEmpty()) {
            for (Map.Entry<Long, Verdict> e : truth.entrySet()) {
                long id = e.getKey();
                Verdict[] vs = new Verdict[voters.size()];
                int[] conf = new int[voters.size()];
                double[][] probs = new double[voters.size()][];
                boolean complete = true;
                boolean allProbs = true;
                for (int i = 0; i < voters.size(); i++) {
                    VoteRow r = byVoter.get(voters.get(i)).get(id);
                    if (r == null) { complete = false; break; }
                    vs[i] = parseVerdict(r.verdict()).orElseThrow();
                    conf[i] = r.confidence();
                    probs[i] = LlmResult.decodeProbs(r.probs());
                    if (probs[i] == null) allProbs = false;
                }
                if (!complete) { excluded++; continue; }
                FindingInfo fi = info.get(id);
                samples.add(new EnsembleSample(id, e.getValue(), vs, conf,
                    fi != null && fi.source() != null ? fi.source() : "",
                    fi != null && fi.repository() != null ? fi.repository() : "",
                    allProbs ? probs : null));
            }
        }

        return new EnsembleDataset(voters, samples, coverage, truth.size(), excluded, invalid,
            new ArrayList<>(available));
    }

    /**
     * Every finding (labelled or not) that all {@code voters} have a valid verdict for, using each
     * voter's latest result. {@link EnsembleSample#truth()} is null: these are the findings a fitted
     * ensemble can be applied to. Ordered by finding id.
     */
    public static List<EnsembleSample> completeVoteSamples(List<VoteRow> votes, List<Voter> voters,
                                                           Map<Long, FindingInfo> info) {
        Map<Voter, Map<Long, VoteRow>> byVoter = new HashMap<>();
        for (Voter v : voters) byVoter.put(v, new HashMap<>());
        for (VoteRow r : votes) {
            if (r.model() == null || r.promptVersion() == null || parseVerdict(r.verdict()).isEmpty()) continue;
            Map<Long, VoteRow> m = byVoter.get(new Voter(r.model(), r.promptVersion()));
            if (m != null) m.merge(r.findingId(), r, (a, b) -> a.resultId() >= b.resultId() ? a : b);
        }
        if (voters.isEmpty()) return List.of();
        List<EnsembleSample> out = new ArrayList<>();
        for (Long id : new TreeSet<>(byVoter.get(voters.get(0)).keySet())) {
            Verdict[] vs = new Verdict[voters.size()];
            int[] conf = new int[voters.size()];
            double[][] probs = new double[voters.size()][];
            boolean complete = true;
            boolean allProbs = true;
            for (int i = 0; i < voters.size(); i++) {
                VoteRow r = byVoter.get(voters.get(i)).get(id);
                if (r == null) { complete = false; break; }
                vs[i] = parseVerdict(r.verdict()).orElseThrow();
                conf[i] = r.confidence();
                probs[i] = LlmResult.decodeProbs(r.probs());
                if (probs[i] == null) allProbs = false;
            }
            if (!complete) continue;
            FindingInfo fi = info.get(id);
            out.add(new EnsembleSample(id, null, vs, conf,
                fi != null && fi.source() != null ? fi.source() : "",
                fi != null && fi.repository() != null ? fi.repository() : "",
                allProbs ? probs : null));
        }
        return out;
    }

    /** Test/demo factory from already-built samples. */
    public static EnsembleDataset of(List<Voter> voters, List<EnsembleSample> samples) {
        Map<Voter, Integer> cov = new LinkedHashMap<>();
        for (Voter v : voters) cov.put(v, samples.size());
        return new EnsembleDataset(voters, samples, cov, samples.size(), 0, 0, voters);
    }

    static Optional<Verdict> parseVerdict(String text) {
        if (text == null) return Optional.empty();
        try {
            return Optional.of(Verdict.valueOf(text.trim().toUpperCase(Locale.ROOT)));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    static boolean isEnsembleOutput(Voter v) {
        return EnsembleApplier.PROMPT_VERSION.equals(v.promptVersion());
    }

    private static boolean isMock(Voter v) {
        return v.model().trim().equalsIgnoreCase("mock");
    }
}
