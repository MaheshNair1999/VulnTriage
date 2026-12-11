package com.vulntriage.ensemble;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.vulntriage.domain.enums.Verdict;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * Writes the analysis as {@code report.html} (self-contained, inline SVG charts),
 * {@code predictions.csv} (one row per finding) and {@code summary.json}.
 * All numbers use {@link Locale#ROOT} so the output is identical on every OS/locale.
 */
public final class EnsembleReportWriter {

    public static final String HTML = "report.html";
    public static final String CSV = "predictions.csv";
    public static final String JSON = "summary.json";

    private static final Verdict[] V = Verdict.values();

    private EnsembleReportWriter() {}

    /** Writes all three files into {@code outDir} (created if missing). */
    public static void writeAll(EnsembleAnalysis.Result r, Path outDir, String sourceLabel) throws IOException {
        Files.createDirectories(outDir);
        String generated = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"));
        Files.writeString(outDir.resolve(HTML), html(r, sourceLabel, generated), StandardCharsets.UTF_8);
        Files.writeString(outDir.resolve(CSV), csv(r), StandardCharsets.UTF_8);
        ObjectMapper mapper = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
        Files.writeString(outDir.resolve(JSON), mapper.writeValueAsString(summary(r, sourceLabel, generated)),
            StandardCharsets.UTF_8);
    }

    // ── Headline selection ────────────────────────────────────────────────

    /** Ensemble that safely closes the most FPs: fewest wrongly closed TPs first, then most FPs. */
    public static EnsembleAnalysis.MethodResult bestAutoClose(EnsembleAnalysis.Result r) {
        EnsembleAnalysis.MethodResult best = null;
        for (EnsembleAnalysis.MethodResult m : r.methods()) {
            if (m.spec().kind() != MethodSpec.Kind.ENSEMBLE) continue;
            if (best == null || m.tpClosed() < best.tpClosed()
                    || (m.tpClosed() == best.tpClosed() && m.fpClosed() > best.fpClosed())) best = m;
        }
        return best;
    }

    // ── JSON ──────────────────────────────────────────────────────────────

    static Map<String, Object> summary(EnsembleAnalysis.Result r, String source, String generated) {
        EnsembleDataset d = r.dataset();
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("generated", generated);
        root.put("database", source);

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("labelledFindings", d.labelledFindings());
        data.put("findingsUsed", d.samples().size());
        data.put("excludedMissingVotes", d.excludedIncomplete());
        data.put("skippedInvalidRows", d.skippedInvalidRows());
        Map<String, Object> classes = new LinkedHashMap<>();
        for (Verdict v : V) classes.put(v.name(), d.classCount(v));
        data.put("groundTruth", classes);
        root.put("data", data);

        Map<String, Object> opts = new LinkedHashMap<>();
        opts.put("folds", r.effectiveFolds());
        opts.put("seed", r.options().seed());
        opts.put("maxTpLoss", r.options().maxTpLoss());
        opts.put("bootstrapResamples", r.options().bootstrapResamples());
        root.put("options", opts);

        List<Map<String, Object>> voters = new ArrayList<>();
        for (int j = 0; j < d.voters().size(); j++) {
            Voter v = d.voters().get(j);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("voter", v.id());
            m.put("model", v.model());
            m.put("promptVersion", v.promptVersion());
            m.put("labelledCoverage", d.labelledCoverage().get(v));
            m.put("balancedAccuracy", num(r.voterBalancedAccuracy().get(j)));
            if (r.softTrust() != null) m.put("softVoteTrust", num(r.softTrust()[j]));
            voters.add(m);
        }
        root.put("voters", voters);
        root.put("softVoteAvailable", d.hasProbabilities());
        root.put("findingsWithTokenProbabilities", d.samplesWithProbs());
        root.put("voterAgreement", matrix(r.voterAgreement()));
        root.put("voterErrorCorrelation", matrix(r.voterErrorCorrelation()));
        root.put("rankingMetric", "mcc");
        root.put("bestSingleModel", r.bestSingleName());
        root.put("bestEnsemble", r.bestEnsemble().spec().name());

        List<Map<String, Object>> methods = new ArrayList<>();
        for (EnsembleAnalysis.MethodResult mr : r.methods()) {
            ClassificationMetrics cm = mr.metrics();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", mr.spec().name());
            m.put("kind", mr.spec().kind().name());
            m.put("n", cm.n());
            m.put("accuracy", num(cm.accuracy()));
            m.put("balancedAccuracy", num(cm.balancedAccuracy()));
            m.put("macroF1", num(cm.macroF1()));
            m.put("macroF1Ci95", Arrays.asList(num(mr.macroF1Ci()[0]), num(mr.macroF1Ci()[1])));
            m.put("mcc", num(cm.mcc()));
            m.put("mccCi95", Arrays.asList(num(mr.mccCi()[0]), num(mr.mccCi()[1])));
            for (Verdict v : V) {
                m.put(v.name().toLowerCase(Locale.ROOT) + "Recall", num(cm.recall(v)));
                m.put(v.name().toLowerCase(Locale.ROOT) + "Precision", num(cm.precision(v)));
            }
            Map<String, Object> conf = new LinkedHashMap<>();
            for (Verdict t : V) {
                Map<String, Object> row = new LinkedHashMap<>();
                for (Verdict p : V) row.put(p.name(), cm.count(t, p));
                conf.put(t.name(), row);
            }
            m.put("confusionTrueByPredicted", conf);
            Map<String, Object> ac = new LinkedHashMap<>();
            ac.put("fpClosed", mr.fpClosed());
            ac.put("tpWronglyClosed", mr.tpClosed());
            ac.put("reviewClosed", mr.reviewClosed());
            ac.put("calibrationTps", mr.calibrationTps());
            ac.put("fpClosedShare", num(d.classCount(Verdict.FP) == 0 ? Double.NaN
                : (double) mr.fpClosed() / d.classCount(Verdict.FP)));
            m.put("safeAutoClose", ac);
            m.put("mcNemarPValueVsBestSingle", num(mr.pValueVsBestSingle()));
            m.put("mccDiffVsBestSingle", num(mr.mccDiffVsBestSingle()[0]));
            m.put("mccDiffVsBestSingleCi95", Arrays.asList(num(mr.mccDiffVsBestSingle()[1]), num(mr.mccDiffVsBestSingle()[2])));
            methods.add(m);
        }
        root.put("methods", methods);
        return root;
    }

    private static Object num(double v) {
        return Double.isNaN(v) || Double.isInfinite(v) ? null : Math.round(v * 1e6) / 1e6;
    }

    // ── CSV ───────────────────────────────────────────────────────────────

    static String csv(EnsembleAnalysis.Result r) {
        EnsembleDataset d = r.dataset();
        StringBuilder sb = new StringBuilder();
        List<String> header = new ArrayList<>(List.of("finding_id", "repository", "source", "truth"));
        for (Voter v : d.voters()) header.add("vote: " + v.id());
        for (EnsembleAnalysis.MethodResult m : r.methods()) {
            if (m.spec().kind() == MethodSpec.Kind.SINGLE) continue; // identical to the vote columns
            header.add(m.spec().name() + " | verdict");
            header.add(m.spec().name() + " | fp_score");
            header.add(m.spec().name() + " | auto_closed");
        }
        line(sb, header);
        for (int i = 0; i < d.samples().size(); i++) {
            EnsembleSample s = d.samples().get(i);
            List<String> row = new ArrayList<>(List.of(Long.toString(s.findingId()), s.repository(), s.source(),
                s.truth().name()));
            for (Verdict v : s.votes()) row.add(v.name());
            for (EnsembleAnalysis.MethodResult m : r.methods()) {
                if (m.spec().kind() == MethodSpec.Kind.SINGLE) continue;
                Prediction p = m.predictions()[i];
                row.add(p.verdict().name());
                row.add(String.format(Locale.ROOT, "%.6f", p.fpScore()));
                row.add(m.closed()[i] ? "yes" : "no");
            }
            line(sb, row);
        }
        return sb.toString();
    }

    private static void line(StringBuilder sb, List<String> cells) {
        for (int i = 0; i < cells.size(); i++) {
            if (i > 0) sb.append(',');
            String c = cells.get(i) == null ? "" : cells.get(i);
            if (c.contains(",") || c.contains("\"") || c.contains("\n") || c.contains("\r")) {
                sb.append('"').append(c.replace("\"", "\"\"")).append('"');
            } else {
                sb.append(c);
            }
        }
        sb.append("\r\n"); // RFC 4180; opens cleanly in Excel and LibreOffice
    }

    // ── HTML ──────────────────────────────────────────────────────────────

    static String html(EnsembleAnalysis.Result r, String source, String generated) {
        EnsembleDataset d = r.dataset();
        EnsembleAnalysis.MethodResult bestSingle = r.method(r.bestSingleName());
        EnsembleAnalysis.MethodResult bestEns = r.bestEnsemble();
        EnsembleAnalysis.MethodResult bestClose = bestAutoClose(r);
        int nFp = d.classCount(Verdict.FP), nTp = d.classCount(Verdict.TP), nRv = d.classCount(Verdict.REVIEW);

        StringBuilder h = new StringBuilder(64_000);
        h.append("<!doctype html><html lang=\"en\"><head><meta charset=\"utf-8\">")
         .append("<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">")
         .append("<title>Ensemble Triage Report</title><style>").append(CSS).append("</style></head><body><main>");

        // Header
        h.append("<header><p class=\"eyebrow\">VulnTriage · LLM ensemble experiment</p>")
         .append("<h1>Do several models vote better than one?</h1>")
         .append("<p class=\"lede\">").append(d.voters().size()).append(" models compared with ")
         .append(esc(ensembleNames(r))).append(" on ").append(d.samples().size())
         .append(" manually labelled findings, ranked by Matthews correlation (MCC) and scored by ").append(r.effectiveFolds())
         .append("-fold cross-validation (every number comes from findings the method was not trained on).</p>")
         .append("<p class=\"meta\">Database: ").append(esc(source)).append(" · Generated ").append(esc(generated))
         .append("</p></header>");

        // Headline cards
        h.append("<section class=\"cards\">");
        card(h, "Best single model", f3(bestSingle.metrics().mcc()), "MCC · " + bestSingle.spec().name());
        double[] diff = bestEns.mccDiffVsBestSingle();
        card(h, "Best ensemble", f3(bestEns.metrics().mcc()),
            "MCC · " + bestEns.spec().name() + " · " + delta(diff[0]) + " vs best single (95% CI "
                + f3(diff[1]) + " to " + f3(diff[2]) + (diff[1] > 0 ? ", significant)" : ", not significant)"));
        if (bestClose.totalClosed() == 0) {
            card(h, "False positives closed automatically", "0",
                "no ensemble was confident enough to dismiss any finding without risking a real TP");
        } else {
            card(h, "False positives closed automatically",
                nFp == 0 ? "–" : pct((double) bestClose.fpClosed() / nFp),
                bestClose.fpClosed() + " of " + nFp + " FPs · " + bestClose.tpClosed() + " real TP"
                    + (bestClose.tpClosed() == 1 ? "" : "s") + " wrongly closed · " + bestClose.spec().name());
        }
        card(h, "Always-FP baseline accuracy", pct(r.method("Always FP (baseline)").metrics().accuracy()),
            "why accuracy is not used to rank methods");
        h.append("</section>");

        // Data
        h.append("<section><h2>Data</h2><p>")
         .append(d.labelledFindings()).append(" findings have a manual label; ")
         .append(d.samples().size()).append(" of them were triaged by every selected model and are used. ")
         .append("Ground truth: <b>").append(nFp).append(" FP</b>, <b>").append(nTp).append(" TP</b>, <b>")
         .append(nRv).append(" REVIEW</b>.");
        if (d.excludedIncomplete() > 0) {
            h.append(" ").append(d.excludedIncomplete())
             .append(" labelled findings were left out because at least one model has no verdict for them.");
        }
        if (d.skippedInvalidRows() > 0) {
            h.append(" ").append(d.skippedInvalidRows()).append(" stored rows had an unknown verdict and were ignored.");
        }
        h.append("</p><div class=\"scroll\"><table><thead><tr><th>Model @ prompt</th><th class=\"n\">Labelled findings triaged</th>")
         .append("<th class=\"n\">Balanced accuracy</th>")
         .append(r.softTrust() != null ? "<th class=\"n\">Soft-vote trust</th>" : "")
         .append("</tr></thead><tbody>");
        for (int j = 0; j < d.voters().size(); j++) {
            Voter v = d.voters().get(j);
            h.append("<tr><td>").append(esc(v.id())).append("</td><td class=\"n\">")
             .append(d.labelledCoverage().get(v)).append("</td><td class=\"n\">")
             .append(f3(r.voterBalancedAccuracy().get(j))).append("</td>")
             .append(r.softTrust() != null ? "<td class=\"n\">" + f3(r.softTrust()[j]) + "</td>" : "")
             .append("</tr>");
        }
        h.append("</tbody></table></div>");
        if (r.softTrust() != null) {
            h.append("<p class=\"note\">Soft-vote trust is the weight the calibrated soft vote gives each model's ")
             .append("token probabilities (0 = ignored; an equal share is ").append(f3(1.0 / d.voters().size()))
             .append(").</p>");
        } else {
            h.append("<p class=\"note\">The calibrated soft vote is not shown: ").append(d.samplesWithProbs())
             .append(" of ").append(d.samples().size()).append(" findings have token probabilities from every ")
             .append("model. Triage records them automatically with Ollama; re-run the models on these findings ")
             .append("to enable it.</p>");
        }
        if (d.voters().size() >= 2) {
            h.append("<h3>Do the models make the same mistakes?</h3>")
             .append("<p>Agreement is how often two models give the same verdict. Error correlation is the ")
             .append("correlation between &ldquo;model A is wrong&rdquo; and &ldquo;model B is wrong&rdquo;: ")
             .append("near 1 means they repeat each other's errors, so combining them gains little; ")
             .append("near 0 means independent errors, which voting can exploit.</p>")
             .append(pairTable(r));
        }
        h.append("</section>");

        // Chart 1: macro-F1
        h.append("<section><h2>Classification quality</h2>")
         .append("<p>MCC (Matthews correlation) is 0 for guessing or for always giving the same answer, 1 for perfect ")
         .append("and negative for worse than guessing. Unlike accuracy it cannot be inflated by the many false ")
         .append("positives. Whiskers show 95% bootstrap intervals.</p>");
        List<Bar> mccBars = new ArrayList<>();
        List<Double> extent = new ArrayList<>();
        for (EnsembleAnalysis.MethodResult m : r.methods()) {
            mccBars.add(new Bar(m.spec().name(), m.metrics().mcc(), m.mccCi()[0], m.mccCi()[1],
                kindClass(m.spec().kind()), f3(m.metrics().mcc())));
            extent.add(m.metrics().mcc());
            extent.add(m.mccCi()[0]);
            extent.add(m.mccCi()[1]);
        }
        double[] range = axisRange(extent);
        h.append(barChart(mccBars, range[0], range[1], true, "MCC per method"));
        h.append(legend()).append("</section>");

        // Chart 2: safe auto-close
        h.append("<section><h2>Safe auto-close</h2>")
         .append("<p>How many false positives each method could dismiss without a human. The cut-off is ")
         .append("<b>conformal</b>: a finding is closed only if its FP score is higher than that of all but ")
         .append(pct(r.options().maxTpLoss())).append(" of known real TPs, scored out-of-sample, which bounds the ")
         .append("chance of closing a real TP at about ").append(pct(r.options().maxTpLoss()))
         .append(" for findings that resemble the reviewed ones. Results are on the held-out findings.</p>")
         .append("<p class=\"note\">").append(esc(autoCloseGuaranteeNote(r))).append("</p>");
        List<Bar> acBars = new ArrayList<>();
        for (EnsembleAnalysis.MethodResult m : r.methods()) {
            if (m.spec().kind() == MethodSpec.Kind.BASELINE) continue;
            double share = nFp == 0 ? 0 : (double) m.fpClosed() / nFp;
            acBars.add(new Bar(m.spec().name(), share, Double.NaN, Double.NaN, kindClass(m.spec().kind()),
                m.fpClosed() + " FP · " + m.tpClosed() + " TP lost" + (nRv > 0 ? " · " + m.reviewClosed() + " REVIEW" : "")));
        }
        h.append(barChart(acBars, 0.0, 1.0, false, "Share of false positives closed automatically"));
        h.append("</section>");

        // Chart 3: model size trend
        String trend = sizeTrend(r);
        if (trend != null) {
            h.append("<section><h2>Model size</h2><p>MCC of single models by parameter count, with the best ensemble as a ")
             .append("reference line. If larger models score clearly higher, that supports moving to bigger models ")
             .append("(and the GPUs to run them); compare the intervals in the table before drawing that conclusion.</p>").append(trend).append("</section>");
        }

        // Full table
        h.append("<section><h2>All metrics</h2><div class=\"scroll\"><table><thead><tr>")
         .append("<th>Method</th><th class=\"n\">MCC [95% CI]</th><th class=\"n\">Macro-F1 [95% CI]</th>")
         .append("<th class=\"n\">Balanced acc.</th><th class=\"n\">Accuracy</th><th class=\"n\">TP recall</th>")
         .append("<th class=\"n\">TP precision</th><th class=\"n\">FP recall</th><th class=\"n\">Sent to REVIEW</th>")
         .append("<th class=\"n\">Auto-closed FP / TP</th><th class=\"n\">MCC vs best single [95% CI]</th>")
         .append("<th class=\"n\">McNemar p</th></tr></thead><tbody>");
        for (EnsembleAnalysis.MethodResult m : r.methods()) {
            ClassificationMetrics c = m.metrics();
            h.append("<tr class=\"").append(kindClass(m.spec().kind())).append("\"><td>")
             .append(esc(m.spec().name())).append("</td><td class=\"n\">").append(f3(c.mcc()))
             .append(" <span class=\"ci\">[").append(f3(m.mccCi()[0])).append(", ").append(f3(m.mccCi()[1]))
             .append("]</span></td><td class=\"n\">").append(f3(c.macroF1()))
             .append(" <span class=\"ci\">[").append(f3(m.macroF1Ci()[0])).append(", ").append(f3(m.macroF1Ci()[1]))
             .append("]</span></td><td class=\"n\">").append(f3(c.balancedAccuracy()))
             .append("</td><td class=\"n\">").append(f3(c.accuracy()))
             .append("</td><td class=\"n\">").append(f3(c.recall(Verdict.TP)))
             .append("</td><td class=\"n\">").append(f3(c.precision(Verdict.TP)))
             .append("</td><td class=\"n\">").append(f3(c.recall(Verdict.FP)))
             .append("</td><td class=\"n\">").append(pct(c.n() == 0 ? 0 : (double) c.predictedCount(Verdict.REVIEW) / c.n()))
             .append("</td><td class=\"n\">").append(m.fpClosed()).append(" / ").append(m.tpClosed())
             .append("</td><td class=\"n\">").append(Double.isNaN(m.mccDiffVsBestSingle()[0]) ? "–"
                 : delta(m.mccDiffVsBestSingle()[0]) + " <span class=\"ci\">[" + f3(m.mccDiffVsBestSingle()[1]) + ", "
                   + f3(m.mccDiffVsBestSingle()[2]) + "]</span>")
             .append("</td><td class=\"n\">").append(Double.isNaN(m.pValueVsBestSingle()) ? "–" : p(m.pValueVsBestSingle()))
             .append("</td></tr>");
        }
        h.append("</tbody></table></div><p class=\"note\">FP recall = share of real false positives the method labels FP. ")
         .append("“MCC vs best single” is a paired bootstrap on the same findings against ").append(esc(r.bestSingleName()))
         .append(": if the whole interval is above 0 the ensemble is reliably better. McNemar p tests only the raw ")
         .append("number of correct answers, which also rewards answering FP more often; read it together with MCC.</p></section>");

        // Confusion matrices
        h.append("<section><h2>Confusion matrices</h2><p>Rows are the manual label, columns the method's verdict.</p>");
        for (EnsembleAnalysis.MethodResult m : r.methods()) {
            h.append("<details><summary>").append(esc(m.spec().name())).append("</summary><table class=\"cm\"><thead><tr><th>true \\ predicted</th>");
            for (Verdict v : V) h.append("<th class=\"n\">").append(v.name()).append("</th>");
            h.append("</tr></thead><tbody>");
            for (Verdict t : V) {
                h.append("<tr><th>").append(t.name()).append("</th>");
                for (Verdict pv : V) {
                    h.append("<td class=\"n").append(t == pv ? " diag" : "").append("\">")
                     .append(m.metrics().count(t, pv)).append("</td>");
                }
                h.append("</tr>");
            }
            h.append("</tbody></table></details>");
        }
        h.append("</section>");

        // Methods
        h.append("<section><h2>Methods</h2><dl>");
        Set<String> described = new HashSet<>();
        for (EnsembleAnalysis.MethodResult m : r.methods()) {
            String key = m.spec().kind() == MethodSpec.Kind.SINGLE ? "single" : m.spec().name();
            if (!described.add(key)) continue;
            h.append("<dt>").append(m.spec().kind() == MethodSpec.Kind.SINGLE ? "Single model" : esc(m.spec().name()))
             .append("</dt><dd>").append(esc(m.spec().description())).append("</dd>");
        }
        h.append("</dl></section>");

        // Caveats
        h.append("<section><h2>Read with care</h2><ul>");
        for (String c : caveats(r)) h.append("<li>").append(esc(c)).append("</li>");
        h.append("</ul></section>");

        // Reproducibility
        h.append("<section><h2>Reproducibility</h2><p class=\"meta\">").append(r.effectiveFolds())
         .append(" stratified folds · seed ").append(r.options().seed()).append(" · auto-close risk target ")
         .append(fmt(r.options().maxTpLoss(), 3)).append(" · ").append(r.options().bootstrapResamples())
         .append(" bootstrap resamples · predictions per finding in ").append(CSV).append(", numbers in ").append(JSON)
         .append(".</p></section>");

        h.append("</main></body></html>\n");
        return h.toString();
    }

    /** Plain-text warnings about how far the results can be trusted (shown in the app and the HTML). */
    public static List<String> caveats(EnsembleAnalysis.Result r) {
        EnsembleDataset d = r.dataset();
        int nTp = d.classCount(Verdict.TP), nRv = d.classCount(Verdict.REVIEW);
        List<String> out = new ArrayList<>();
        if (nTp < 30) {
            out.add("Only " + nTp + " true positives: TP-related numbers have wide uncertainty (see the intervals).");
        }
        double chance = 1.0 / Math.max(2, Methods.presentClasses(d.samples()));
        for (int j = 0; j < d.voters().size(); j++) {
            if (r.voterBalancedAccuracy().get(j) <= chance) {
                out.add(d.voters().get(j).id() + " is at or below chance on balanced accuracy ("
                    + f3(r.voterBalancedAccuracy().get(j)) + " vs " + f3(chance) + ").");
            }
        }
        if (nRv == 0) {
            out.add("No finding in this set has a REVIEW label, so every REVIEW verdict counts as a mistake, "
                + "and averages (balanced accuracy, macro-F1) are over FP and TP only.");
        }
        if (d.voters().size() == 2) {
            out.add("With only two models there is little to combine: when they disagree, the ensemble "
                + "has to learn from your labels which one to believe. Three or more models, ideally "
                + "from different families, give the ensemble much more to work with.");
        }
        if (!d.hasProbabilities()) {
            out.add("Calibrated soft vote is unavailable: only " + d.samplesWithProbs() + " of "
                + d.samples().size() + " findings have token probabilities from every model. "
                + "Triage with Ollama records them from now on.");
        }
        out.add(autoCloseGuaranteeNote(r));
        double worstCorr = Double.NEGATIVE_INFINITY;
        for (int a = 0; a < d.voters().size(); a++)
            for (int b = a + 1; b < d.voters().size(); b++)
                worstCorr = Math.max(worstCorr, r.voterErrorCorrelation()[a][b]);
        if (worstCorr > 0.5) {
            out.add("Some models repeat each other's mistakes (error correlation up to " + f3(worstCorr)
                + "), so combining them gains little.");
        }
        Set<String> models = new HashSet<>();
        for (Voter v : d.voters()) models.add(v.model());
        if (models.size() < d.voters().size()) {
            out.add("Some voters are the same model with different prompts; their mistakes are strongly "
                + "correlated, which limits what voting can gain.");
        }
        if (d.excludedIncomplete() > 0) {
            out.add("Only findings triaged by every selected model are compared (" + d.excludedIncomplete()
                + " labelled findings left out); run every model on the same findings to use all labels.");
        }
        out.add("Models that share training data make correlated mistakes; voting helps most when models come "
            + "from different families.");
        out.add("Self-reported LLM confidence is not used: in this project it did not separate right from wrong answers.");
        return out;
    }

    /** Names of the ensemble methods in the result, for headings. */
    static String ensembleNames(EnsembleAnalysis.Result r) {
        List<String> names = new ArrayList<>();
        for (EnsembleAnalysis.MethodResult m : r.methods())
            if (m.spec().kind() == MethodSpec.Kind.ENSEMBLE) names.add(m.spec().name().toLowerCase(Locale.ROOT));
        return names.isEmpty() ? "no ensemble" : String.join(" and ", names);
    }

    /** What the auto-close guarantee can and cannot promise given how many TPs there are to calibrate on. */
    static String autoCloseGuaranteeNote(EnsembleAnalysis.Result r) {
        int calib = Integer.MAX_VALUE;
        for (EnsembleAnalysis.MethodResult m : r.methods())
            if (m.spec().kind() == MethodSpec.Kind.ENSEMBLE) calib = Math.min(calib, m.calibrationTps());
        if (calib == Integer.MAX_VALUE) calib = 0;
        double target = r.options().maxTpLoss();
        if (calib < 2) {
            return "Safe auto-close could not be calibrated: it needs at least 2 reviewed true positives in the "
                + "training findings, so nothing is closed automatically.";
        }
        double minAlpha = AutoClosePolicy.minimumAlpha(calib);
        if (target < minAlpha - 1e-9) {
            return "Safe auto-close: with " + calib + " known true positives the smallest risk that can be promised "
                + "is " + pct(minAlpha) + ", above the " + pct(target) + " you asked for, so nothing is closed "
                + "automatically. Review more true positives or allow a higher risk.";
        }
        return "Safe auto-close: with " + calib + " known true positives the risk of closing a real TP is bounded "
            + "by about " + pct(target) + " (best possible with this many: " + pct(minAlpha) + "). The bound "
            + "assumes new findings resemble the reviewed ones.";
    }

    private static String pairTable(EnsembleAnalysis.Result r) {
        EnsembleDataset d = r.dataset();
        StringBuilder t = new StringBuilder("<div class=\"scroll\"><table><thead><tr><th>Model A</th><th>Model B</th>")
            .append("<th class=\"n\">Agreement</th><th class=\"n\">Error correlation</th></tr></thead><tbody>");
        for (int a = 0; a < d.voters().size(); a++)
            for (int b = a + 1; b < d.voters().size(); b++)
                t.append("<tr><td>").append(esc(d.voters().get(a).id())).append("</td><td>")
                 .append(esc(d.voters().get(b).id())).append("</td><td class=\"n\">")
                 .append(pct(r.voterAgreement()[a][b])).append("</td><td class=\"n\">")
                 .append(f3(r.voterErrorCorrelation()[a][b])).append("</td></tr>");
        return t.append("</tbody></table></div>").toString();
    }

    private static List<List<Object>> matrix(double[][] m) {
        List<List<Object>> rows = new ArrayList<>();
        for (double[] row : m) {
            List<Object> out = new ArrayList<>();
            for (double v : row) out.add(num(v));
            rows.add(out);
        }
        return rows;
    }

    private static void card(StringBuilder h, String label, String value, String sub) {
        h.append("<div class=\"card\"><div class=\"label\">").append(esc(label)).append("</div><div class=\"value\">")
         .append(esc(value)).append("</div><div class=\"sub\">").append(esc(sub)).append("</div></div>");
    }

    private static String legend() {
        return "<p class=\"legend\"><span class=\"sw k-baseline\"></span>baseline<span class=\"sw k-single\"></span>single model"
            + "<span class=\"sw k-ensemble\"></span>ensemble</p>";
    }

    private static String kindClass(MethodSpec.Kind k) {
        return switch (k) {
            case BASELINE -> "k-baseline";
            case SINGLE -> "k-single";
            case ENSEMBLE -> "k-ensemble";
        };
    }

    // ── SVG charts ────────────────────────────────────────────────────────

    record Bar(String label, double value, double lo, double hi, String cssClass, String annotation) {}

    /** Axis range covering {@code values} and 0, rounded out to 0.1. */
    public static double[] axisRange(List<Double> values) {
        double lo = 0, hi = 0;
        for (double v : values) {
            if (Double.isNaN(v)) continue;
            lo = Math.min(lo, v);
            hi = Math.max(hi, v);
        }
        // round outward to 0.1; the 1e-9 nudge keeps exact tenths (e.g. 0.0, -0.1, 1.0) where they are
        lo = Math.max(-1, Math.floor(lo * 10 + 1e-9) / 10);
        hi = Math.min(1, Math.ceil(hi * 10 - 1e-9) / 10);
        if (hi - lo < 0.2) hi = Math.min(1, lo + 0.2);
        return new double[] {lo, hi};
    }

    static String barChart(List<Bar> bars, double min, double max, boolean whiskers, String title) {
        int labelW = 250, plotW = 330, annW = 190, rowH = 30, top = 24, bottom = 26;
        int width = labelW + plotW + annW;
        int height = top + bars.size() * rowH + bottom;
        StringBuilder s = new StringBuilder();
        s.append("<figure class=\"chart\"><svg viewBox=\"0 0 ").append(width).append(' ').append(height)
         .append("\" role=\"img\" aria-label=\"").append(esc(title)).append("\">");
        double span = max - min;
        java.util.function.DoubleUnaryOperator xOf = v -> labelW + plotW * (Math.max(min, Math.min(max, v)) - min) / span;
        for (int t = 0; t <= 4; t++) {
            double value = min + span * t / 4.0;
            double x = xOf.applyAsDouble(value);
            s.append("<line class=\"grid\" x1=\"").append(fmt(x, 1)).append("\" y1=\"").append(top - 6)
             .append("\" x2=\"").append(fmt(x, 1)).append("\" y2=\"").append(height - bottom).append("\"/>")
             .append("<text class=\"tick\" x=\"").append(fmt(x, 1)).append("\" y=\"").append(height - 8)
             .append("\" text-anchor=\"middle\">").append(fmt(value, 2)).append("</text>");
        }
        double zeroX = xOf.applyAsDouble(0);
        if (min < 0) {
            s.append("<line class=\"zero\" x1=\"").append(fmt(zeroX, 1)).append("\" y1=\"").append(top - 6)
             .append("\" x2=\"").append(fmt(zeroX, 1)).append("\" y2=\"").append(height - bottom).append("\"/>");
        }
        for (int i = 0; i < bars.size(); i++) {
            Bar b = bars.get(i);
            double y = top + i * rowH;
            double vx = Double.isNaN(b.value()) ? zeroX : xOf.applyAsDouble(b.value());
            double x0 = Math.min(zeroX, vx), w = Math.abs(vx - zeroX);
            String label = b.label().length() > 36 ? b.label().substring(0, 35) + "…" : b.label();
            s.append("<g><title>").append(esc(b.label())).append(": ").append(esc(b.annotation())).append("</title>")
             .append("<text class=\"lbl\" x=\"").append(labelW - 10).append("\" y=\"").append(fmt(y + rowH / 2.0 + 4, 1))
             .append("\" text-anchor=\"end\">").append(esc(label)).append("</text>")
             .append("<rect class=\"bar ").append(b.cssClass()).append("\" x=\"").append(fmt(x0, 1)).append("\" y=\"")
             .append(fmt(y + 6, 1)).append("\" width=\"").append(fmt(w, 1)).append("\" height=\"").append(rowH - 12)
             .append("\" rx=\"3\"/>");
            if (whiskers && !Double.isNaN(b.lo()) && !Double.isNaN(b.hi())) {
                double x1 = xOf.applyAsDouble(b.lo());
                double x2 = xOf.applyAsDouble(b.hi());
                double cy = y + rowH / 2.0;
                s.append("<line class=\"whisker\" x1=\"").append(fmt(x1, 1)).append("\" y1=\"").append(fmt(cy, 1))
                 .append("\" x2=\"").append(fmt(x2, 1)).append("\" y2=\"").append(fmt(cy, 1)).append("\"/>")
                 .append("<line class=\"whisker\" x1=\"").append(fmt(x1, 1)).append("\" y1=\"").append(fmt(cy - 5, 1))
                 .append("\" x2=\"").append(fmt(x1, 1)).append("\" y2=\"").append(fmt(cy + 5, 1)).append("\"/>")
                 .append("<line class=\"whisker\" x1=\"").append(fmt(x2, 1)).append("\" y1=\"").append(fmt(cy - 5, 1))
                 .append("\" x2=\"").append(fmt(x2, 1)).append("\" y2=\"").append(fmt(cy + 5, 1)).append("\"/>");
            }
            s.append("<text class=\"ann\" x=\"").append(labelW + plotW + 10).append("\" y=\"")
             .append(fmt(y + rowH / 2.0 + 4, 1)).append("\">").append(esc(b.annotation())).append("</text></g>");
        }
        s.append("</svg><figcaption>").append(esc(title)).append("</figcaption></figure>");
        return s.toString();
    }

    /** Scatter of single-model macro-F1 against parameter count; null if fewer than 2 sizes. */
    static String sizeTrend(EnsembleAnalysis.Result r) {
        List<double[]> pts = new ArrayList<>();
        List<String> names = new ArrayList<>();
        Set<Double> sizes = new TreeSet<>();
        for (int j = 0; j < r.dataset().voters().size(); j++) {
            Voter v = r.dataset().voters().get(j);
            OptionalDouble size = v.sizeBillions();
            if (size.isEmpty()) continue;
            pts.add(new double[] {size.getAsDouble(), r.method(v.id()).metrics().mcc()});
            names.add(v.id());
            sizes.add(size.getAsDouble());
        }
        if (sizes.size() < 2) return null;
        double maxX = 0;
        for (double[] p : pts) maxX = Math.max(maxX, p[0]);
        maxX = Math.ceil(maxX * 1.15);
        int left = 48, right = 24, top = 18, bottom = 40, w = 760, h = 320;
        double pw = w - left - right, ph = h - top - bottom;
        EnsembleAnalysis.MethodResult ens = r.bestEnsemble();
        List<Double> ys = new ArrayList<>();
        for (double[] p : pts) ys.add(p[1]);
        ys.add(ens.metrics().mcc());
        double[] yr = axisRange(ys);
        java.util.function.DoubleUnaryOperator yOf = v -> top + ph - ph * (Math.max(yr[0], Math.min(yr[1], v)) - yr[0]) / (yr[1] - yr[0]);
        StringBuilder s = new StringBuilder("<figure class=\"chart\"><svg viewBox=\"0 0 760 320\" role=\"img\" "
            + "aria-label=\"MCC by model size\">");
        for (int t = 0; t <= 4; t++) {
            double value = yr[0] + (yr[1] - yr[0]) * t / 4.0;
            double y = yOf.applyAsDouble(value);
            s.append("<line class=\"grid\" x1=\"").append(left).append("\" y1=\"").append(fmt(y, 1)).append("\" x2=\"")
             .append(w - right).append("\" y2=\"").append(fmt(y, 1)).append("\"/><text class=\"tick\" x=\"")
             .append(left - 8).append("\" y=\"").append(fmt(y + 4, 1)).append("\" text-anchor=\"end\">")
             .append(fmt(value, 2)).append("</text>");
        }
        for (double sz : sizes) {
            double x = left + pw * sz / maxX;
            s.append("<text class=\"tick\" x=\"").append(fmt(x, 1)).append("\" y=\"").append(h - 18)
             .append("\" text-anchor=\"middle\">").append(fmt(sz, sz % 1 == 0 ? 0 : 1)).append("B</text>");
        }
        s.append("<text class=\"tick\" x=\"").append(fmt(left + pw / 2, 1)).append("\" y=\"").append(h - 2)
         .append("\" text-anchor=\"middle\">parameters (billions)</text>");
        double ey = yOf.applyAsDouble(ens.metrics().mcc());
        s.append("<line class=\"ref\" x1=\"").append(left).append("\" y1=\"").append(fmt(ey, 1)).append("\" x2=\"")
         .append(w - right).append("\" y2=\"").append(fmt(ey, 1)).append("\"/><text class=\"ann\" x=\"")
         .append(w - right).append("\" y=\"").append(fmt(ey - 6, 1)).append("\" text-anchor=\"end\">")
         .append(esc(ens.spec().name())).append(" ").append(f3(ens.metrics().mcc())).append("</text>");
        for (int i = 0; i < pts.size(); i++) {
            double x = left + pw * pts.get(i)[0] / maxX;
            double y = yOf.applyAsDouble(pts.get(i)[1]);
            s.append("<g><title>").append(esc(names.get(i))).append(": ").append(f3(pts.get(i)[1])).append("</title>")
             .append("<circle class=\"pt\" cx=\"").append(fmt(x, 1)).append("\" cy=\"").append(fmt(y, 1))
             .append("\" r=\"5\"/><text class=\"ann\" x=\"").append(fmt(x + 8, 1)).append("\" y=\"")
             .append(fmt(y - 8, 1)).append("\">").append(esc(names.get(i))).append("</text></g>");
        }
        s.append("</svg><figcaption>MCC of single models by size; dashed line = best ensemble</figcaption></figure>");
        return s.toString();
    }

    // ── Formatting ────────────────────────────────────────────────────────

    static String fmt(double v, int decimals) {
        if (Double.isNaN(v)) return "–";
        if (Double.isInfinite(v)) return v > 0 ? "∞" : "−∞";
        return String.format(Locale.ROOT, "%." + decimals + "f", v);
    }

    static String f3(double v) { return fmt(v, 3); }

    static String pct(double v) { return Double.isNaN(v) ? "–" : String.format(Locale.ROOT, "%.1f%%", v * 100); }

    static String p(double v) { return v < 0.001 ? "<0.001" : fmt(v, 3); }

    static String delta(double v) { return (v >= 0 ? "+" : "−") + fmt(Math.abs(v), 3); }

    static String esc(String s) {
        if (s == null) return "";
        StringBuilder b = new StringBuilder(s.length());
        for (char c : s.toCharArray()) {
            switch (c) {
                case '&' -> b.append("&amp;");
                case '<' -> b.append("&lt;");
                case '>' -> b.append("&gt;");
                case '"' -> b.append("&quot;");
                case '\'' -> b.append("&#39;");
                default -> b.append(c);
            }
        }
        return b.toString();
    }

    private static final String CSS = """
        :root{--bg:#f7f7f5;--surface:#fff;--text:#1d1d1f;--muted:#6b6b70;--line:#e3e3e0;
          --single:#4a78c2;--ensemble:#c2603a;--baseline:#a3a3a8;--diag:#eef3ea}
        @media (prefers-color-scheme:dark){:root{--bg:#17181a;--surface:#212225;--text:#ececec;--muted:#a0a0a6;
          --line:#34363a;--single:#6f9be0;--ensemble:#e08158;--baseline:#6d6e73;--diag:#26332a}}
        *{box-sizing:border-box}body{margin:0;background:var(--bg);color:var(--text);
          font:15px/1.55 system-ui,-apple-system,"Segoe UI",Roboto,Ubuntu,sans-serif}
        main{max-width:1040px;margin:0 auto;padding:32px 16px 64px}
        header{margin-bottom:24px}.eyebrow{color:var(--ensemble);font-weight:600;letter-spacing:.04em;
          text-transform:uppercase;font-size:12px;margin:0}h1{font-size:28px;line-height:1.2;margin:6px 0 10px}
        .lede{font-size:16px;max-width:760px;margin:0 0 6px}.meta,.note,.legend,figcaption{color:var(--muted);font-size:13px}
        h2{font-size:19px;margin:0 0 8px}h3{font-size:15px;margin:18px 0 6px}section{background:var(--surface);border:1px solid var(--line);
          border-radius:10px;padding:20px;margin:16px 0}
        .cards{display:grid;grid-template-columns:repeat(auto-fit,minmax(170px,1fr));gap:12px;background:none;
          border:0;padding:0}.card{background:var(--surface);border:1px solid var(--line);border-radius:10px;padding:16px}
        .card .label{color:var(--muted);font-size:13px}.card .value{font-size:30px;font-weight:650;margin:4px 0;
          font-variant-numeric:tabular-nums}.card .sub{color:var(--muted);font-size:12.5px}
        .scroll{overflow-x:auto}table{border-collapse:collapse;width:100%;font-size:13.5px}
        th,td{padding:7px 10px;border-bottom:1px solid var(--line);text-align:left;white-space:nowrap}
        th{font-weight:600;color:var(--muted)}.n{text-align:right;font-variant-numeric:tabular-nums}
        .ci{color:var(--muted);font-size:12px}tr.k-ensemble td:first-child{font-weight:600}
        table.cm{width:auto;margin:8px 0 4px}td.diag{background:var(--diag);font-weight:600}
        details{border-top:1px solid var(--line);padding:6px 0}summary{cursor:pointer}
        .chart{margin:8px 0}.chart svg{width:100%;height:auto;display:block}
        .grid{stroke:var(--line)}.tick,.ann{fill:var(--muted);font-size:11.5px}.lbl{fill:var(--text);font-size:12.5px}
        .bar.k-single,.sw.k-single{fill:var(--single);background:var(--single)}
        .bar.k-ensemble,.sw.k-ensemble{fill:var(--ensemble);background:var(--ensemble)}
        .bar.k-baseline,.sw.k-baseline{fill:var(--baseline);background:var(--baseline)}
        .whisker{stroke:var(--text);stroke-width:1.4}.zero{stroke:var(--muted);stroke-width:1.2}.ref{stroke:var(--ensemble);stroke-width:1.6;stroke-dasharray:6 4}
        .pt{fill:var(--single)}.sw{display:inline-block;width:11px;height:11px;border-radius:2px;margin:0 6px 0 14px;
          vertical-align:-1px}.sw:first-child{margin-left:0}dt{font-weight:600;margin-top:10px}dd{margin:2px 0 0}
        """;
}
