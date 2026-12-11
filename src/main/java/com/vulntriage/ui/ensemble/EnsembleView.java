package com.vulntriage.ui.ensemble;

import com.vulntriage.app.AppContext;
import com.vulntriage.domain.enums.Verdict;
import com.vulntriage.ensemble.ClassificationMetrics;
import com.vulntriage.ensemble.EnsembleAnalysis;
import com.vulntriage.ensemble.EnsembleDataset;
import com.vulntriage.ensemble.EnsembleReportWriter;
import com.vulntriage.ensemble.MethodSpec;
import com.vulntriage.ensemble.Voter;
import com.vulntriage.repository.api.EnsembleDataReader;
import javafx.concurrent.Task;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.control.*;
import javafx.scene.layout.*;
import javafx.scene.paint.Color;
import javafx.scene.shape.Line;
import javafx.scene.shape.Rectangle;
import javafx.stage.DirectoryChooser;

import java.io.File;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;

import static com.vulntriage.config.ThemeColors.*;

/**
 * Ensemble screen: combines the verdicts of several triage models (each model + prompt
 * version is one voter) and shows whether the combined vote beats the best single model.
 *
 * <p>All computation runs on a background {@link Task}; the database is only read.
 * Every number is out-of-fold (stratified 5-fold cross-validation, seed 42), so the trained
 * methods are never scored on findings they learned from.
 */
public class EnsembleView {

    private static final String[] TP_LOSS_LABELS = {
        "No real TP may be auto-closed", "Allow 1% of real TPs", "Allow 5% of real TPs"};
    private static final double[] TP_LOSS_VALUES = {0.0, 0.01, 0.05};

    private static final double CHART_WIDTH = 380;
    private static final double LABEL_WIDTH = 240;

    private final AppContext ctx = AppContext.getInstance();

    // Raw rows read once per visit; the dataset is rebuilt in memory when the selection changes
    private List<EnsembleDataReader.VoteRow> votes = List.of();
    private List<EnsembleDataReader.TruthRow> truths = List.of();
    private Map<Long, EnsembleDataReader.FindingInfo> info = Map.of();

    private final List<CheckBox> voterChecks = new ArrayList<>();
    private VBox voterList;
    private Label coverageLabel;
    private ComboBox<String> tpLossBox;
    private Button runBtn;
    private Button exportBtn;
    private Label statusLabel;
    private ProgressIndicator spinner;
    private VBox resultArea;

    private EnsembleAnalysis.Result lastResult;

    public Node build() {
        VBox root = new VBox(0);
        root.setStyle("-fx-background-color: " + BG + ";");
        root.getChildren().addAll(buildHeader(), buildBody());
        loadData();
        return root;
    }

    // ── Header ─────────────────────────────────────────────────────────────

    private HBox buildHeader() {
        HBox header = new HBox(12);
        header.setPadding(new Insets(18, 28, 14, 28));
        header.setAlignment(Pos.CENTER_LEFT);
        header.setStyle("-fx-background-color: " + CARD + "; "
            + "-fx-border-color: " + BORDER + "; -fx-border-width: 0 0 1 0;");

        VBox titleBlock = new VBox(2);
        Label title = new Label("Ensemble");
        title.setStyle("-fx-font-size: 18px; -fx-font-weight: bold; -fx-text-fill: " + TEXT + ";");
        Label sub = new Label("Combine several models' verdicts and check whether the vote beats any single model.");
        sub.setStyle("-fx-font-size: 12px; -fx-text-fill: " + MUTED + ";");
        titleBlock.getChildren().addAll(title, sub);

        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);

        spinner = new ProgressIndicator();
        spinner.setPrefSize(22, 22);
        spinner.setVisible(false);

        runBtn = primaryBtn("▶  Run Ensemble");
        runBtn.setDisable(true);
        runBtn.setOnAction(e -> runAnalysis());

        exportBtn = secondaryBtn("⬇  Export Report");
        exportBtn.setDisable(true);
        exportBtn.setOnAction(e -> exportReport());

        header.getChildren().addAll(titleBlock, spacer, spinner, runBtn, exportBtn);
        return header;
    }

    // ── Body ───────────────────────────────────────────────────────────────

    private ScrollPane buildBody() {
        VBox body = new VBox(24);
        body.setPadding(new Insets(24, 32, 24, 32));
        body.setStyle("-fx-background-color: " + BG + ";");

        statusLabel = new Label("Loading triage results…");
        statusLabel.setWrapText(true);
        statusLabel.setStyle("-fx-font-size: 13px; -fx-text-fill: " + MUTED + ";");

        resultArea = new VBox(24);

        body.getChildren().addAll(buildSetupCard(), statusLabel, resultArea);

        ScrollPane scroll = new ScrollPane(body);
        scroll.setFitToWidth(true);
        scroll.setStyle("-fx-background-color: " + BG
            + "; -fx-background: " + BG + "; -fx-border-color: transparent;");
        VBox.setVgrow(scroll, Priority.ALWAYS);
        return scroll;
    }

    private VBox buildSetupCard() {
        VBox card = card();

        Label heading = sectionTitle("Models in the vote");
        Label help = new Label("Each model + prompt version that has triaged labelled findings is one voter. "
            + "Only findings that every ticked voter has triaged are compared, so all methods are scored on "
            + "exactly the same findings.");
        help.setWrapText(true);
        help.setStyle("-fx-font-size: 12px; -fx-text-fill: " + MUTED + ";");

        voterList = new VBox(6);

        coverageLabel = new Label();
        coverageLabel.setStyle("-fx-font-size: 12px; -fx-font-weight: bold; -fx-text-fill: " + TEXT + ";");

        Label lossLabel = new Label("Safe auto-close:");
        lossLabel.setStyle("-fx-font-size: 12px; -fx-text-fill: " + DIM + ";");
        tpLossBox = new ComboBox<>();
        tpLossBox.getItems().addAll(TP_LOSS_LABELS);
        tpLossBox.getSelectionModel().selectFirst();
        tpLossBox.setStyle("-fx-font-size: 12px;");
        Label lossHelp = new Label("how many real TPs a method may dismiss when it closes false positives on its own");
        lossHelp.setStyle("-fx-font-size: 11px; -fx-text-fill: " + MUTED + ";");
        HBox lossRow = new HBox(10, lossLabel, tpLossBox, lossHelp);
        lossRow.setAlignment(Pos.CENTER_LEFT);

        card.getChildren().addAll(heading, help, voterList, coverageLabel, lossRow);
        return card;
    }

    // ── Loading ────────────────────────────────────────────────────────────

    private void loadData() {
        Task<Void> task = new Task<>() {
            @Override protected Void call() {
                try (EnsembleDataReader reader = ctx.ensembleDataReader()) {
                    votes = reader.readVotes();
                    truths = reader.readGroundTruth();
                    info = reader.readFindingInfo();
                }
                return null;
            }
        };
        task.setOnSucceeded(e -> showVoters());
        task.setOnFailed(e -> statusLabel.setText("Could not read triage results: "
            + messageOf(task.getException())));
        startDaemon(task, "ensemble-load");
    }

    private void showVoters() {
        EnsembleDataset all = EnsembleDataset.build(votes, truths, info, v -> true, false);
        voterChecks.clear();
        voterList.getChildren().clear();

        if (all.labelledFindings() == 0) {
            statusLabel.setText("No manual reviews yet. Label findings in Review first; the ensemble needs "
                + "ground truth to learn how much to trust each model.");
            updateCoverage();
            return;
        }
        if (all.availableVoters().isEmpty()) {
            statusLabel.setText("No LLM triage results yet. Run Triage with at least two models first.");
            updateCoverage();
            return;
        }

        for (Voter v : all.availableVoters()) {
            int covered = all.labelledCoverage().getOrDefault(v, 0);
            CheckBox cb = new CheckBox(v.id() + "   ·   " + covered + " labelled findings triaged");
            cb.setUserData(v);
            cb.getProperties().put("coverage", covered);
            cb.setSelected(covered > 0);
            cb.setDisable(covered == 0);
            cb.setStyle("-fx-font-size: 12px; -fx-text-fill: " + TEXT + ";");
            cb.selectedProperty().addListener((obs, was, now) -> updateCoverage());
            voterChecks.add(cb);
            voterList.getChildren().add(cb);
        }
        updateCoverage();
        if (all.availableVoters().size() < 2) {
            statusLabel.setText("Only one model has triage results so far. In Settings pick another Ollama model, "
                + "then run Triage on the same findings with the same prompt version, and come back here.");
        } else {
            statusLabel.setText("Tick the models to combine and click Run Ensemble.");
        }
    }

    private Set<Voter> selectedVoters() {
        Set<Voter> s = new LinkedHashSet<>();
        for (CheckBox cb : voterChecks) if (cb.isSelected()) s.add((Voter) cb.getUserData());
        return s;
    }

    private EnsembleDataset selectedDataset() {
        Set<Voter> sel = selectedVoters();
        return EnsembleDataset.build(votes, truths, info, sel::contains, false);
    }

    private void updateCoverage() {
        Set<Voter> sel = selectedVoters();
        if (sel.size() < 2) {
            coverageLabel.setText("Tick at least two models.");
            runBtn.setDisable(true);
            return;
        }
        EnsembleDataset d = selectedDataset();
        coverageLabel.setText(d.samples().size() + " labelled findings were triaged by all " + sel.size()
            + " ticked models  (" + d.classCount(Verdict.FP) + " FP · " + d.classCount(Verdict.TP) + " TP · "
            + d.classCount(Verdict.REVIEW) + " REVIEW)");
        runBtn.setDisable(d.samples().size() < 10);
        if (d.samples().size() < 10) {
            coverageLabel.setText(coverageLabel.getText()
                + "  —  at least 10 are needed; triage the same findings with every model.");
        }
    }

    // ── Run ────────────────────────────────────────────────────────────────

    private void runAnalysis() {
        EnsembleDataset data = selectedDataset();
        double maxTpLoss = TP_LOSS_VALUES[Math.max(0, tpLossBox.getSelectionModel().getSelectedIndex())];
        EnsembleAnalysis.Options opt = new EnsembleAnalysis.Options(5, 42L, maxTpLoss, 1000);

        setBusy(true);
        statusLabel.setText("Running 5-fold cross-validation on " + data.samples().size() + " findings…");
        Task<EnsembleAnalysis.Result> task = new Task<>() {
            @Override protected EnsembleAnalysis.Result call() {
                return EnsembleAnalysis.run(data, opt);
            }
        };
        task.setOnSucceeded(e -> {
            setBusy(false);
            lastResult = task.getValue();
            exportBtn.setDisable(false);
            statusLabel.setText("Every number below comes from findings the method was not trained on "
                + "(stratified 5-fold cross-validation, seed 42). Methods are ranked by MCC.");
            render(lastResult);
        });
        task.setOnFailed(e -> {
            setBusy(false);
            statusLabel.setText("Ensemble failed: " + messageOf(task.getException()));
        });
        startDaemon(task, "ensemble-run");
    }

    private void setBusy(boolean busy) {
        spinner.setVisible(busy);
        runBtn.setDisable(busy);
        exportBtn.setDisable(busy || lastResult == null);
        voterChecks.forEach(cb -> cb.setDisable(busy || Integer.valueOf(0).equals(cb.getProperties().get("coverage"))));
        tpLossBox.setDisable(busy);
        if (!busy) updateCoverage();   // re-applies the Run button rules for the current selection
    }

    // ── Results ────────────────────────────────────────────────────────────

    private void render(EnsembleAnalysis.Result r) {
        resultArea.getChildren().clear();
        EnsembleDataset d = r.dataset();
        EnsembleAnalysis.MethodResult single = r.method(r.bestSingleName());
        EnsembleAnalysis.MethodResult ens = r.bestEnsemble();
        EnsembleAnalysis.MethodResult close = EnsembleReportWriter.bestAutoClose(r);
        double[] diff = ens.mccDiffVsBestSingle();
        int nFp = d.classCount(Verdict.FP);

        // Headline cards
        HBox cards = new HBox(16);
        cards.getChildren().addAll(
            statCard("Best single model", f3(single.metrics().mcc()), BLUE,
                "MCC · " + single.spec().name()),
            statCard("Best ensemble", f3(ens.metrics().mcc()), diff[1] > 0 ? GREEN : AMBER,
                "MCC · " + ens.spec().name() + "\n" + signed(diff[0]) + " vs best single (95% CI "
                    + f3(diff[1]) + " to " + f3(diff[2]) + ")"),
            close.totalClosed() == 0
                ? statCard("FPs closed automatically", "0", MUTED,
                    "no method was confident enough to dismiss a finding without risking a real TP")
                : statCard("FPs closed automatically", pct(nFp == 0 ? 0 : (double) close.fpClosed() / nFp), TEAL,
                    close.fpClosed() + " of " + nFp + " FPs · " + close.tpClosed() + " real TP"
                        + (close.tpClosed() == 1 ? "" : "s") + " lost · " + close.spec().name()),
            statCard("Findings compared", Integer.toString(d.samples().size()), PURPLE,
                nFp + " FP · " + d.classCount(Verdict.TP) + " TP · " + d.classCount(Verdict.REVIEW) + " REVIEW")
        );
        cards.getChildren().forEach(n -> {
            HBox.setHgrow(n, Priority.ALWAYS);
            ((Region) n).setPrefWidth(0);          // equal-width cards regardless of text length
            ((Region) n).setMaxWidth(Double.MAX_VALUE);
        });

        resultArea.getChildren().addAll(cards, verdictBanner(r, single, ens, diff), mccChart(r),
            metricsTable(r), weightsCard(r), caveatsCard(r), methodsCard(r));
    }

    private Node verdictBanner(EnsembleAnalysis.Result r, EnsembleAnalysis.MethodResult single,
                               EnsembleAnalysis.MethodResult ens, double[] diff) {
        String text;
        String color;
        String bg;
        if (diff[1] > 0) {
            text = ens.spec().name() + " is reliably better than the best single model ("
                + single.spec().name() + "): its MCC is higher by " + f3(diff[0])
                + " and the whole 95% interval is above zero.";
            color = GREEN_DIM;
            bg = GREEN_BG;
        } else if (diff[0] > 0) {
            text = ens.spec().name() + " scores higher than the best single model (+" + f3(diff[0])
                + " MCC), but the difference is not reliable yet (the 95% interval includes zero). "
                + "More varied models or more labelled findings would settle it.";
            color = AMBER_DIM;
            bg = AMBER_BG;
        } else {
            text = "Combining these models does not beat the best single model (" + single.spec().name()
                + "). Voting helps when the models are individually better than chance and make different mistakes.";
            color = RED_DIM;
            bg = RED_LIGHT_BG;
        }
        Label l = new Label(text);
        l.setWrapText(true);
        l.setStyle("-fx-font-size: 13px; -fx-text-fill: " + color + ";");
        VBox box = new VBox(l);
        box.setPadding(new Insets(14, 18, 14, 18));
        box.setStyle("-fx-background-color: " + bg + "; -fx-background-radius: 8;");
        return box;
    }

    /** Horizontal bars of MCC per method with 95% bootstrap whiskers and a zero line. */
    private Node mccChart(EnsembleAnalysis.Result r) {
        VBox card = card();
        Label heading = sectionTitle("MCC per method");
        Label help = new Label("MCC is 0 for guessing or always giving the same answer, 1 for perfect and negative "
            + "for worse than guessing. Whiskers show 95% bootstrap intervals.");
        help.setWrapText(true);
        help.setStyle("-fx-font-size: 12px; -fx-text-fill: " + MUTED + ";");

        List<Double> extent = new ArrayList<>();
        for (EnsembleAnalysis.MethodResult m : r.methods()) {
            extent.add(m.metrics().mcc());
            extent.add(m.mccCi()[0]);
            extent.add(m.mccCi()[1]);
        }
        double[] range = EnsembleReportWriter.axisRange(extent);
        double lo = range[0], hi = range[1];

        VBox rows = new VBox(4);
        for (EnsembleAnalysis.MethodResult m : r.methods()) {
            Label name = new Label(m.spec().name());
            name.setMinWidth(LABEL_WIDTH);
            name.setPrefWidth(LABEL_WIDTH);
            name.setAlignment(Pos.CENTER_RIGHT);
            name.setStyle("-fx-font-size: 12px; -fx-text-fill: " + TEXT + ";"
                + (m.spec().kind() == MethodSpec.Kind.ENSEMBLE ? " -fx-font-weight: bold;" : ""));

            Pane plot = new Pane();
            plot.setMinSize(CHART_WIDTH, 24);
            plot.setPrefSize(CHART_WIDTH, 24);
            plot.setMaxSize(CHART_WIDTH, 24);
            double zero = x(0, lo, hi);
            Line zeroLine = new Line(zero, 0, zero, 24);
            zeroLine.setStroke(Color.web(MUTED));
            double vx = x(m.metrics().mcc(), lo, hi);
            Rectangle bar = new Rectangle(Math.min(zero, vx), 5, Math.max(1, Math.abs(vx - zero)), 14);
            bar.setArcWidth(3);
            bar.setArcHeight(3);
            bar.setFill(Color.web(kindColor(m.spec().kind())));
            plot.getChildren().addAll(zeroLine, bar);
            if (!Double.isNaN(m.mccCi()[0])) {
                double x1 = x(m.mccCi()[0], lo, hi), x2 = x(m.mccCi()[1], lo, hi);
                for (Line ln : List.of(new Line(x1, 12, x2, 12), new Line(x1, 8, x1, 16), new Line(x2, 8, x2, 16))) {
                    ln.setStroke(Color.web(TEXT));
                    plot.getChildren().add(ln);
                }
            }

            Label val = new Label(f3(m.metrics().mcc()));
            val.setStyle("-fx-font-size: 12px; -fx-font-family: 'Courier New'; -fx-text-fill: " + DIM + ";");

            HBox row = new HBox(12, name, plot, val);
            row.setAlignment(Pos.CENTER_LEFT);
            rows.getChildren().add(row);
        }

        // Axis labels
        Pane axis = new Pane();
        axis.setMinSize(CHART_WIDTH, 16);
        axis.setPrefSize(CHART_WIDTH, 16);
        for (int t = 0; t <= 4; t++) {
            double v = lo + (hi - lo) * t / 4.0;
            Label tick = new Label(String.format(Locale.ROOT, "%.2f", v));
            tick.setStyle("-fx-font-size: 10px; -fx-text-fill: " + MUTED + ";");
            tick.setLayoutX(x(v, lo, hi) - 12);
            axis.getChildren().add(tick);
        }
        Region pad = new Region();
        pad.setMinWidth(LABEL_WIDTH);
        HBox axisRow = new HBox(12, pad, axis);

        HBox legend = new HBox(14, legendItem("baseline", MethodSpec.Kind.BASELINE),
            legendItem("single model", MethodSpec.Kind.SINGLE), legendItem("ensemble", MethodSpec.Kind.ENSEMBLE));
        legend.setPadding(new Insets(6, 0, 0, LABEL_WIDTH + 12));

        card.getChildren().addAll(heading, help, rows, axisRow, legend);
        return card;
    }

    private static double x(double v, double lo, double hi) {
        double c = Math.max(lo, Math.min(hi, v));
        return CHART_WIDTH * (c - lo) / (hi - lo);
    }

    private Node legendItem(String text, MethodSpec.Kind kind) {
        Rectangle sw = new Rectangle(10, 10, Color.web(kindColor(kind)));
        sw.setArcWidth(2);
        sw.setArcHeight(2);
        Label l = new Label(text);
        l.setStyle("-fx-font-size: 11px; -fx-text-fill: " + MUTED + ";");
        HBox h = new HBox(5, sw, l);
        h.setAlignment(Pos.CENTER_LEFT);
        return h;
    }

    private static String kindColor(MethodSpec.Kind k) {
        return switch (k) {
            case BASELINE -> MUTED;
            case SINGLE -> BLUE;
            case ENSEMBLE -> AMBER;
        };
    }

    private Node metricsTable(EnsembleAnalysis.Result r) {
        VBox card = card();
        card.getChildren().add(sectionTitle("All metrics"));

        GridPane g = new GridPane();
        g.setHgap(18);
        g.setVgap(8);
        String[] headers = {"Method", "MCC [95% CI]", "Balanced acc.", "Accuracy", "TP recall", "TP precision",
            "FP recall", "Sent to REVIEW", "Auto-closed FP / TP", "MCC vs best single [95% CI]"};
        for (int c = 0; c < headers.length; c++) {
            Label h = new Label(headers[c]);
            h.setStyle("-fx-font-size: 11px; -fx-font-weight: bold; -fx-text-fill: " + MUTED + ";");
            g.add(h, c, 0);
        }
        int row = 1;
        for (EnsembleAnalysis.MethodResult m : r.methods()) {
            ClassificationMetrics c = m.metrics();
            double[] d = m.mccDiffVsBestSingle();
            String[] cells = {
                m.spec().name(),
                f3(c.mcc()) + "  [" + f3(m.mccCi()[0]) + ", " + f3(m.mccCi()[1]) + "]",
                f3(c.balancedAccuracy()),
                f3(c.accuracy()),
                f3(c.recall(Verdict.TP)),
                f3(c.precision(Verdict.TP)),
                f3(c.recall(Verdict.FP)),
                pct(c.n() == 0 ? 0 : (double) c.predictedCount(Verdict.REVIEW) / c.n()),
                m.fpClosed() + " / " + m.tpClosed(),
                Double.isNaN(d[0]) ? "–" : signed(d[0]) + "  [" + f3(d[1]) + ", " + f3(d[2]) + "]"
            };
            for (int col = 0; col < cells.length; col++) {
                Label l = new Label(cells[col]);
                boolean ensemble = m.spec().kind() == MethodSpec.Kind.ENSEMBLE;
                l.setStyle("-fx-font-size: 12px; -fx-text-fill: " + TEXT + ";"
                    + (col == 0 && ensemble ? " -fx-font-weight: bold;" : "")
                    + (col > 0 ? " -fx-font-family: 'Courier New';" : ""));
                g.add(l, col, row);
            }
            row++;
        }
        ScrollPane sp = new ScrollPane(g);
        sp.setFitToHeight(true);
        sp.setStyle("-fx-background-color: transparent; -fx-background: " + CARD + "; -fx-border-color: transparent;");

        Label note = new Label("TP recall = share of real vulnerabilities the method calls TP. FP recall = share of "
            + "false positives it calls FP. Auto-closed = findings dismissed without a human at the chosen safety "
            + "level. MCC vs best single is a paired bootstrap on the same findings: if the whole interval is "
            + "above 0 the ensemble is reliably better.");
        note.setWrapText(true);
        note.setStyle("-fx-font-size: 11px; -fx-text-fill: " + MUTED + ";");
        card.getChildren().addAll(sp, note);
        return card;
    }

    private Node weightsCard(EnsembleAnalysis.Result r) {
        VBox card = card();
        card.getChildren().add(sectionTitle("How much each model is trusted"));
        GridPane g = new GridPane();
        g.setHgap(24);
        g.setVgap(6);
        String[] headers = {"Model @ prompt", "Balanced accuracy", "Weighted-vote weight"};
        for (int c = 0; c < headers.length; c++) {
            Label h = new Label(headers[c]);
            h.setStyle("-fx-font-size: 11px; -fx-font-weight: bold; -fx-text-fill: " + MUTED + ";");
            g.add(h, c, 0);
        }
        List<Voter> voters = r.dataset().voters();
        for (int j = 0; j < voters.size(); j++) {
            g.add(cell(voters.get(j).id(), false), 0, j + 1);
            g.add(cell(f3(r.voterBalancedAccuracy().get(j)), true), 1, j + 1);
            g.add(cell(f3(r.weightedVoteWeights()[j]), true), 2, j + 1);
        }
        card.getChildren().add(g);
        if (r.weightedVoteFellBack()) {
            Label n = new Label("No model beats chance on balanced accuracy, so the weighted vote gives every model "
                + "the same weight (it equals the majority vote).");
            n.setWrapText(true);
            n.setStyle("-fx-font-size: 11px; -fx-text-fill: " + MUTED + ";");
            card.getChildren().add(n);
        }
        return card;
    }

    private Node caveatsCard(EnsembleAnalysis.Result r) {
        VBox card = card();
        card.getChildren().add(sectionTitle("Read with care"));
        for (String c : EnsembleReportWriter.caveats(r)) {
            Label l = new Label("•  " + c);
            l.setWrapText(true);
            l.setStyle("-fx-font-size: 12px; -fx-text-fill: " + DIM + ";");
            card.getChildren().add(l);
        }
        return card;
    }

    private Node methodsCard(EnsembleAnalysis.Result r) {
        VBox content = new VBox(8);
        Set<String> seen = new HashSet<>();
        for (EnsembleAnalysis.MethodResult m : r.methods()) {
            boolean single = m.spec().kind() == MethodSpec.Kind.SINGLE;
            if (!seen.add(single ? "single" : m.spec().name())) continue;
            Label name = new Label(single ? "Single model" : m.spec().name());
            name.setStyle("-fx-font-size: 12px; -fx-font-weight: bold; -fx-text-fill: " + TEXT + ";");
            Label desc = new Label(m.spec().description());
            desc.setWrapText(true);
            desc.setStyle("-fx-font-size: 12px; -fx-text-fill: " + DIM + ";");
            content.getChildren().addAll(name, desc);
        }
        TitledPane tp = new TitledPane("How the methods work", content);
        tp.setExpanded(false);
        return tp;
    }

    // ── Export ─────────────────────────────────────────────────────────────

    private void exportReport() {
        if (lastResult == null) return;
        DirectoryChooser dc = new DirectoryChooser();
        dc.setTitle("Choose a folder for the ensemble report");
        File dir = dc.showDialog(exportBtn.getScene().getWindow());
        if (dir == null) return;
        Path out = dir.toPath().resolve("ensemble-report-"
            + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")));
        EnsembleAnalysis.Result result = lastResult;
        String project = projectName();

        Task<Void> task = new Task<>() {
            @Override protected Void call() throws Exception {
                EnsembleReportWriter.writeAll(result, out, project);
                return null;
            }
        };
        task.setOnSucceeded(e -> {
            Path html = out.resolve(EnsembleReportWriter.HTML);
            statusLabel.setText("Report saved to " + out.toAbsolutePath()
                + "  (report.html, predictions.csv, summary.json)");
            openInBrowser(html);
        });
        task.setOnFailed(e -> statusLabel.setText("Export failed: " + messageOf(task.getException())));
        startDaemon(task, "ensemble-export");
    }

    /** Opens a file with the OS default program, without blocking the UI. Failure is harmless. */
    private static void openInBrowser(Path file) {
        String path = file.toAbsolutePath().toString();
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        List<String> cmd = os.contains("win") ? List.of("rundll32", "url.dll,FileProtocolHandler", path)
            : os.contains("mac") ? List.of("open", path)
            : List.of("xdg-open", path);
        Thread t = new Thread(() -> {
            try {
                new ProcessBuilder(cmd).redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
            } catch (Exception ignored) {
                // the saved path is shown in the status line
            }
        }, "ensemble-open-report");
        t.setDaemon(true);
        t.start();
    }

    private static String projectName() {
        String url = System.getProperty("vulntriage.db.url", "jdbc:sqlite:vulntriage.db");
        try {
            Path p = Paths.get(url.replace("jdbc:sqlite:", "")).getFileName();
            return p == null ? "project" : p.toString();
        } catch (Exception e) {
            return "project";
        }
    }

    // ── Small helpers ──────────────────────────────────────────────────────

    private static void startDaemon(Task<?> task, String name) {
        Thread t = new Thread(task, name);
        t.setDaemon(true);
        t.start();
    }

    private static String messageOf(Throwable t) {
        if (t == null) return "unknown error";
        return t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
    }

    private VBox card() {
        VBox card = new VBox(12);
        card.setPadding(new Insets(18, 20, 18, 20));
        card.setStyle("-fx-background-color: " + CARD + "; -fx-background-radius: 10; "
            + "-fx-effect: dropshadow(gaussian, rgba(0,0,0,0.05), 8, 0, 0, 2);");
        return card;
    }

    private Label sectionTitle(String text) {
        Label l = new Label(text);
        l.setStyle("-fx-font-size: 15px; -fx-font-weight: bold; -fx-text-fill: " + TEXT + ";");
        return l;
    }

    private Label cell(String text, boolean mono) {
        Label l = new Label(text);
        l.setStyle("-fx-font-size: 12px; -fx-text-fill: " + TEXT + ";"
            + (mono ? " -fx-font-family: 'Courier New';" : ""));
        return l;
    }

    private VBox statCard(String label, String value, String color, String description) {
        VBox card = card();
        card.setSpacing(6);
        Rectangle bar = new Rectangle(32, 4);
        bar.setFill(Color.web(color));
        bar.setArcWidth(4);
        bar.setArcHeight(4);
        Label valLabel = new Label(value);
        valLabel.setStyle("-fx-font-size: 30px; -fx-font-weight: bold; "
            + "-fx-text-fill: " + color + "; -fx-font-family: 'Courier New';");
        Label nameLabel = new Label(label);
        nameLabel.setStyle("-fx-font-size: 11px; -fx-font-weight: bold; -fx-text-fill: " + MUTED + ";");
        Label descLabel = new Label(description);
        descLabel.setStyle("-fx-font-size: 10px; -fx-text-fill: " + MUTED + ";");
        descLabel.setWrapText(true);
        card.getChildren().addAll(bar, valLabel, nameLabel, descLabel);
        return card;
    }

    private Button primaryBtn(String text) {
        Button b = new Button(text);
        b.setStyle("-fx-background-color: " + BLUE + "; -fx-text-fill: white; "
            + "-fx-background-radius: 6; -fx-font-size: 12px; -fx-padding: 7 16;");
        return b;
    }

    private Button secondaryBtn(String text) {
        Button b = new Button(text);
        b.setStyle("-fx-background-color: " + SURFACE + "; -fx-text-fill: " + DIM + "; "
            + "-fx-background-radius: 6; -fx-font-size: 12px; -fx-padding: 7 14; "
            + "-fx-border-color: " + BORDER + "; -fx-border-radius: 6;");
        return b;
    }

    private static String f3(double v) {
        return Double.isNaN(v) ? "–" : String.format(Locale.ROOT, "%.3f", v);
    }

    private static String pct(double v) {
        return Double.isNaN(v) ? "–" : String.format(Locale.ROOT, "%.1f%%", v * 100);
    }

    private static String signed(double v) {
        return Double.isNaN(v) ? "–" : (v >= 0 ? "+" : "-") + String.format(Locale.ROOT, "%.3f", Math.abs(v));
    }
}
