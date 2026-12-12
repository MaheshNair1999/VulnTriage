package com.vulntriage.ui.evaluation;

import com.vulntriage.app.AppContext;
import com.vulntriage.domain.EvaluationRun;
import com.vulntriage.domain.Finding;
import com.vulntriage.domain.LlmResult;
import com.vulntriage.domain.ManualReview;
import com.vulntriage.domain.enums.Verdict;
import com.vulntriage.ensemble.ClassificationMetrics;
import com.vulntriage.ensemble.EnsembleApplier;
import com.vulntriage.evaluation.EvaluationReport;
import com.vulntriage.evaluation.MetricsCalculator;
import com.vulntriage.export.CsvExporter;
import com.vulntriage.export.HtmlReportExporter;
import com.vulntriage.export.JsonExporter;
import javafx.beans.property.ReadOnlyObjectWrapper;
import javafx.collections.FXCollections;
import javafx.geometry.HPos;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.control.*;
import javafx.scene.layout.*;
import javafx.stage.FileChooser;

import java.io.File;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.ToDoubleFunction;
import java.util.stream.Collectors;

import static com.vulntriage.config.ThemeColors.*;

/**
 * Evaluation screen: how well did each model's verdicts match your manual ground truth?
 *
 * <p>Layout, top to bottom: one comparison table (a row per model + prompt version; ensembles
 * are marked and listed after the single models), then a detail panel for the picked row
 * (plain-language summary, confusion matrix, verdict mix), then a collapsed per-scanner table.
 * Models are never blended: every number belongs to exactly one row.
 */
public class EvaluationView {

    private static final int    MIN_RELIABLE_N = 30;
    private static final double ROW_HEIGHT     = 36;

    private final AppContext ctx = AppContext.getInstance();
    private final MetricsCalculator calculator = new MetricsCalculator();

    private ComboBox<RunItem> runSelector;
    private Label             statusLabel;
    private VBox              resultsArea;
    private VBox              detailArea;
    private CheckBox          sharedOnlyBox;

    private Row               selectedRow;
    private List<Finding>     findings = List.of();

    // ── Build ──────────────────────────────────────────────────────────────

    public Node build() {
        VBox root = new VBox(0);
        root.setStyle("-fx-background-color: " + BG + ";");
        root.getChildren().addAll(buildHeader(), buildBody());
        return root;
    }

    private HBox buildHeader() {
        HBox header = new HBox(12);
        header.setPadding(new Insets(18, 28, 14, 28));
        header.setAlignment(Pos.CENTER_LEFT);
        header.setStyle("-fx-background-color: " + CARD + "; "
            + "-fx-border-color: " + BORDER + "; -fx-border-width: 0 0 1 0;");

        VBox titleBlock = new VBox(2);
        Label title = new Label("Evaluation");
        title.setStyle("-fx-font-size: 18px; -fx-font-weight: bold; -fx-text-fill: " + TEXT + ";");
        Label sub = new Label("How well did each model's verdicts match your manual review?");
        sub.setStyle("-fx-font-size: 12px; -fx-text-fill: " + MUTED + ";");
        titleBlock.getChildren().addAll(title, sub);

        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);

        Label runLbl = new Label("Run:");
        runLbl.setStyle("-fx-font-size: 12px; -fx-font-weight: bold; -fx-text-fill: " + TEXT + ";");
        runSelector = new ComboBox<>();
        runSelector.setPrefWidth(400);
        runSelector.setPromptText("Select an evaluation run…");
        runSelector.setStyle("-fx-font-size: 12px;");
        loadRuns();
        runSelector.valueProperty().addListener((o, a, b) -> loadSelectedRun());

        MenuButton export = new MenuButton("⬇  Export");
        export.setStyle("-fx-background-color: " + SURFACE + "; -fx-text-fill: " + DIM + "; "
            + "-fx-background-radius: 6; -fx-font-size: 12px; "
            + "-fx-border-color: " + BORDER + "; -fx-border-radius: 6;");
        MenuItem exJson = new MenuItem("JSON (metrics)");
        MenuItem exCsv  = new MenuItem("CSV (per-finding results)");
        MenuItem exHtml = new MenuItem("HTML report");
        exJson.setOnAction(e -> exportJson());
        exCsv.setOnAction(e -> exportCsv());
        exHtml.setOnAction(e -> exportHtmlReport());
        export.getItems().addAll(exHtml, exCsv, exJson);

        Button deleteBtn = new Button("⊗  Delete Run");
        deleteBtn.setStyle("-fx-background-color: " + RED_LIGHT_BG + "; -fx-text-fill: " + RED + "; "
            + "-fx-background-radius: 6; -fx-font-size: 12px; -fx-padding: 7 14; "
            + "-fx-border-color: " + RED_BORDER + "; -fx-border-radius: 6;");
        deleteBtn.setOnAction(e -> deleteSelectedRun());

        header.getChildren().addAll(titleBlock, spacer, runLbl, runSelector, export, deleteBtn);
        return header;
    }

    private ScrollPane buildBody() {
        VBox body = new VBox(18);
        body.setPadding(new Insets(22, 32, 28, 32));
        body.setStyle("-fx-background-color: " + BG + ";");

        statusLabel = new Label("Select an evaluation run.");
        statusLabel.setStyle("-fx-font-size: 13px; -fx-text-fill: " + MUTED + ";");
        statusLabel.setWrapText(true);

        resultsArea = new VBox(10);
        detailArea  = new VBox(14);
        body.getChildren().addAll(statusLabel, resultsArea, detailArea);

        javafx.application.Platform.runLater(this::loadSelectedRun);

        ScrollPane scroll = new ScrollPane(body);
        scroll.setFitToWidth(true);
        scroll.setStyle("-fx-background-color: " + BG
            + "; -fx-background: " + BG + "; -fx-border-color: transparent;");
        VBox.setVgrow(scroll, Priority.ALWAYS);
        return scroll;
    }

    // ── Runs ───────────────────────────────────────────────────────────────

    private void loadRuns() {
        List<EvaluationRun> runs = new ArrayList<>(ctx.evalRepo().findAll());
        runs.sort(Comparator
            .comparing((EvaluationRun r) -> r.getCreatedAt(), Comparator.nullsFirst(Comparator.naturalOrder()))
            .thenComparingLong(EvaluationRun::getId).reversed());

        List<RunItem> items = new ArrayList<>();
        items.add(RunItem.all());
        for (EvaluationRun r : runs) {
            long models = ctx.llmRepo().findByEvaluationRunId(r.getId()).stream()
                .map(EvaluationView::voterKey).distinct().count();
            items.add(new RunItem(r, models));
        }
        runSelector.setItems(FXCollections.observableArrayList(items));
        // Default to the newest real run; "All runs" stays one click away at the top.
        runSelector.getSelectionModel().select(items.size() > 1 ? 1 : 0);
    }

    private static String modelOf(LlmResult r) {
        return r.getModelUsed() == null || r.getModelUsed().isBlank() ? "unknown model" : r.getModelUsed();
    }

    /** "model @ prompt version": what identifies one set of triage results. */
    private static String voterKey(LlmResult r) {
        String v = r.getPromptVersion() != null ? r.getPromptVersion() : "unknown";
        return modelOf(r) + " @ " + v;
    }

    private static boolean isEnsemble(LlmResult r) {
        return EnsembleApplier.PROMPT_VERSION.equals(r.getPromptVersion());
    }

    private Set<Long> validFindingIds() {
        return findings.stream().map(Finding::getId).collect(Collectors.toSet());
    }

    // ── Compute ────────────────────────────────────────────────────────────

    /** One table row: a model + prompt version and its scores against the manual verdicts. */
    private record Row(String key, String display, boolean ensemble, String model,
                       Map<Long, LlmResult> latest, ClassificationMetrics m) {
        int n() { return m.n(); }
        double recall()      { return m.recall(Verdict.TP); }
        double precision()   { return m.predictedCount(Verdict.TP) == 0 ? Double.NaN : m.precision(Verdict.TP); }
        double fpAgreement() { return m.recall(Verdict.FP); }
        double accuracy()    { return m.n() == 0 ? Double.NaN : m.accuracy(); }
        double mcc()         { return m.n() == 0 ? Double.NaN : m.mcc(); }
    }

    private void loadSelectedRun() {
        RunItem sel = runSelector == null ? null : runSelector.getValue();
        if (sel == null) { statusLabel.setText("Select an evaluation run."); return; }

        findings = ctx.repositoryRepo().findAll().stream()
            .flatMap(r -> ctx.findingRepo().findByRepositoryId(r.getId()).stream())
            .toList();
        Set<Long> valid = validFindingIds();

        List<LlmResult> scope = sel.isAll()
            ? ctx.llmRepo().findAll()
            : ctx.llmRepo().findByEvaluationRunId(sel.run.getId());

        // Manual ground truth: latest review per finding, orphans dropped.
        Map<Long, ManualReview> reviews = ctx.reviewRepo().findAll().stream()
            .filter(mr -> valid.contains(mr.getFindingId()))
            .collect(Collectors.toMap(ManualReview::getFindingId, r -> r, (a, b) -> b));

        // Latest result per finding for each model + prompt version.
        Map<String, Map<Long, LlmResult>> byVoter = new TreeMap<>();
        Map<String, LlmResult> sample = new LinkedHashMap<>();
        for (LlmResult lr : scope) {
            if (!valid.contains(lr.getFindingId())) continue;
            String key = voterKey(lr);
            sample.putIfAbsent(key, lr);
            byVoter.computeIfAbsent(key, k -> new LinkedHashMap<>())
                   .merge(lr.getFindingId(), lr, (a, b) -> a.getId() > b.getId() ? a : b);
        }

        // Optional fairness filter: only findings that every row covers.
        Set<Long> shared = null;
        if (sharedOnlyBox != null && sharedOnlyBox.isSelected() && byVoter.size() > 1) {
            shared = null;
            for (Map<Long, LlmResult> v : byVoter.values()) {
                Set<Long> ids = v.keySet().stream().filter(reviews::containsKey).collect(Collectors.toSet());
                if (shared == null) shared = new java.util.HashSet<>(ids); else shared.retainAll(ids);
            }
        }

        List<Row> rows = new ArrayList<>();
        for (Map.Entry<String, Map<Long, LlmResult>> e : byVoter.entrySet()) {
            List<Verdict> truth = new ArrayList<>(), pred = new ArrayList<>();
            for (LlmResult lr : e.getValue().values()) {
                ManualReview mr = reviews.get(lr.getFindingId());
                if (mr == null) continue;
                if (shared != null && !shared.contains(lr.getFindingId())) continue;
                truth.add(mr.getVerdict());
                pred.add(lr.getLlmVerdict());
            }
            LlmResult s = sample.get(e.getKey());
            boolean ens = isEnsemble(s);
            String display = e.getKey();
            if (ens && display.endsWith(" @ " + EnsembleApplier.PROMPT_VERSION)) {
                display = display.substring(0, display.length() - (" @ " + EnsembleApplier.PROMPT_VERSION).length());
            }
            rows.add(new Row(e.getKey(), display, ens, modelOf(s), e.getValue(),
                ClassificationMetrics.of(truth, pred)));
        }
        // Single models first, then ensembles; best MCC first inside each group.
        rows.sort(Comparator
            .comparing((Row r) -> r.ensemble())
            .thenComparing(Comparator.comparingDouble((Row r) -> Double.isNaN(r.mcc()) ? -2 : r.mcc()).reversed()));

        Row keep = selectedRow == null ? null
            : rows.stream().filter(r -> r.key().equals(selectedRow.key())).findFirst().orElse(null);

        renderResults(sel, rows, reviews.size(), keep);
    }

    // ── Comparison table ───────────────────────────────────────────────────

    private void renderResults(RunItem sel, List<Row> rows, int reviewedTotal, Row keep) {
        resultsArea.getChildren().clear();
        detailArea.getChildren().clear();
        selectedRow = null;

        int compared = rows.stream().mapToInt(Row::n).max().orElse(0);
        if (rows.isEmpty() || compared == 0) {
            statusLabel.setText(rows.isEmpty()
                ? "This run has no LLM results yet. Run triage first."
                : "No matched pairs found. Manually review some of the findings these models triaged "
                  + "(Review screen), then come back.");
            return;
        }
        statusLabel.setText((sel.isAll() ? "All runs" : sel.run.getName())
            + "  ·  " + rows.size() + (rows.size() == 1 ? " model/prompt" : " models/prompts")
            + "  ·  " + reviewedTotal + " manually reviewed findings in the database");

        Label heading = new Label("Which model did best?");
        heading.setStyle("-fx-font-size: 15px; -fx-font-weight: bold; -fx-text-fill: " + TEXT + ";");

        TableView<Row> table = new TableView<>(FXCollections.observableArrayList(rows));
        table.setFixedCellSize(ROW_HEIGHT);
        table.setPrefHeight(rows.size() * ROW_HEIGHT + 32);
        table.setMinHeight(rows.size() * ROW_HEIGHT + 32);
        table.setColumnResizePolicy(TableView.CONSTRAINED_RESIZE_POLICY_FLEX_LAST_COLUMN);
        table.setPlaceholder(new Label("No results"));
        table.setStyle("-fx-font-size: 12px;");

        TableColumn<Row, Row> nameCol = new TableColumn<>("Model @ prompt version");
        nameCol.setMinWidth(300);
        nameCol.setPrefWidth(440);
        nameCol.setSortable(false);
        nameCol.setCellValueFactory(c -> new ReadOnlyObjectWrapper<>(c.getValue()));
        nameCol.setCellFactory(c -> new TableCell<>() {
            @Override protected void updateItem(Row r, boolean empty) {
                super.updateItem(r, empty);
                if (empty || r == null) { setGraphic(null); setText(null); return; }
                Label name = new Label(r.display());
                name.setStyle("-fx-text-fill: " + TEXT + "; -fx-font-weight: bold;");
                name.setTooltip(new Tooltip(r.key()));
                HBox box = new HBox(8);
                box.setAlignment(Pos.CENTER_LEFT);
                if (r.ensemble()) {
                    Label tag = new Label("ENSEMBLE");
                    tag.setStyle("-fx-background-color: " + BLUE_BG + "; -fx-text-fill: " + BLUE + "; "
                        + "-fx-font-size: 9px; -fx-font-weight: bold; -fx-padding: 2 6; -fx-background-radius: 4;");
                    box.getChildren().add(tag);
                }
                box.getChildren().add(name);
                setGraphic(box);
                setText(null);
            }
        });

        table.getColumns().add(nameCol);
        table.getColumns().add(numCol("Compared", 90, r -> r.n(), false, false, rows,
            "How many manually reviewed findings this row was scored on"));
        table.getColumns().add(numCol("TP recall", 90, Row::recall, true, true, rows,
            "Real vulnerabilities the model caught, out of all real vulnerabilities (higher = fewer missed bugs)"));
        table.getColumns().add(numCol("TP precision", 100, Row::precision, true, true, rows,
            "Of the findings the model called real, how many really were"));
        table.getColumns().add(numCol("FP agreement", 105, Row::fpAgreement, true, true, rows,
            "False positives the model correctly dismissed"));
        table.getColumns().add(numCol("Accuracy", 90, Row::accuracy, true, true, rows,
            "Share of verdicts that matched yours (misleading on its own: 'always FP' scores high)"));
        table.getColumns().add(numCol("MCC", 80, Row::mcc, false, true, rows,
            "Overall score from -1 to 1; 0 = no better than chance. The fairest single number for comparing rows"));

        table.getSelectionModel().selectedItemProperty().addListener((o, a, b) -> renderDetail(b));

        sharedOnlyBox = sharedOnlyBox == null ? new CheckBox() : sharedOnlyBox;
        sharedOnlyBox.setText("Score all rows on the same findings only");
        sharedOnlyBox.setStyle("-fx-font-size: 12px; -fx-text-fill: " + TEXT + ";");
        sharedOnlyBox.setTooltip(new Tooltip("Rows tested on different findings are not directly comparable. "
            + "Tick this to keep only the findings every row covers."));
        sharedOnlyBox.setOnAction(e -> loadSelectedRun());

        Label legend = new Label("Green = best in column.  Click a row for its details.  "
            + "MCC is the fairest overall score (0 = no better than chance); accuracy alone is misleading "
            + "because \"always FP\" already scores high.");
        legend.setWrapText(true);
        legend.setStyle("-fx-font-size: 11px; -fx-text-fill: " + MUTED + "; -fx-font-style: italic;");

        resultsArea.getChildren().addAll(heading, table);

        boolean differing = rows.stream().map(Row::n).distinct().count() > 1;
        if (differing) {
            Label warn = new Label("Rows were scored on different numbers of findings, so they are not directly "
                + "comparable.");
            warn.setWrapText(true);
            warn.setStyle("-fx-font-size: 12px; -fx-text-fill: " + AMBER + "; -fx-font-weight: bold;");
            resultsArea.getChildren().add(warn);
        }
        if (rows.size() > 1) resultsArea.getChildren().add(sharedOnlyBox);
        if (rows.stream().anyMatch(r -> r.n() > 0 && r.n() < MIN_RELIABLE_N)) {
            Label small = new Label("Small sample: some rows have fewer than " + MIN_RELIABLE_N
                + " compared findings, so differences between rows may just be noise.");
            small.setWrapText(true);
            small.setStyle("-fx-font-size: 12px; -fx-text-fill: " + MUTED + ";");
            resultsArea.getChildren().add(small);
        }
        resultsArea.getChildren().add(legend);

        Row pick = keep != null ? keep : rows.get(0);
        table.getSelectionModel().select(pick);
    }

    private TableColumn<Row, Row> numCol(String title, double width, ToDoubleFunction<Row> f,
                                         boolean percent, boolean highlightBest, List<Row> rows, String tip) {
        double best = rows.stream().mapToDouble(f).filter(d -> !Double.isNaN(d)).max().orElse(Double.NaN);
        boolean multiple = rows.size() > 1;

        TableColumn<Row, Row> col = new TableColumn<>();
        Label head = new Label(title);
        head.setTooltip(new Tooltip(tip));
        head.setStyle("-fx-font-size: 11px; -fx-font-weight: bold;");
        col.setGraphic(head);
        col.setPrefWidth(width);
        col.setMinWidth(width);
        col.setSortable(false);
        col.setCellValueFactory(c -> new ReadOnlyObjectWrapper<>(c.getValue()));
        col.setCellFactory(c -> new TableCell<>() {
            @Override protected void updateItem(Row r, boolean empty) {
                super.updateItem(r, empty);
                if (empty || r == null) { setText(null); setStyle(""); return; }
                double v = f.applyAsDouble(r);
                if (Double.isNaN(v)) {
                    setText("—");
                    setStyle("-fx-alignment: CENTER; -fx-text-fill: " + MUTED + ";");
                    return;
                }
                setText(percent ? String.format("%.1f%%", v * 100)
                    : title.equals("MCC") ? String.format("%.3f", v) : String.valueOf((int) v));
                boolean isBest = highlightBest && multiple && v == best && best > 0;
                setStyle("-fx-alignment: CENTER; -fx-font-family: 'Courier New'; -fx-font-weight: bold; "
                    + "-fx-text-fill: " + (isBest ? GREEN : TEXT) + ";");
            }
        });
        return col;
    }

    // ── Detail panel ───────────────────────────────────────────────────────

    private void renderDetail(Row row) {
        detailArea.getChildren().clear();
        selectedRow = row;
        if (row == null) return;
        ClassificationMetrics m = row.m();

        Label title = new Label(row.display() + "  ·  " + row.n() + " findings compared");
        title.setStyle("-fx-font-size: 15px; -fx-font-weight: bold; -fx-text-fill: " + TEXT + ";");
        title.setWrapText(true);

        // Plain-language summary
        int realTotal = m.trueCount(Verdict.TP);
        int caught    = m.count(Verdict.TP, Verdict.TP);
        int missed    = m.count(Verdict.TP, Verdict.FP);
        int toReview  = m.count(Verdict.TP, Verdict.REVIEW);
        int fpTotal   = m.trueCount(Verdict.FP);
        int dismissed = m.count(Verdict.FP, Verdict.FP);
        int falseAlarm = m.count(Verdict.FP, Verdict.TP);

        VBox summary = new VBox(8);
        summary.setPadding(new Insets(16, 20, 16, 20));
        summary.setStyle(cardStyle());
        summary.setMinWidth(330);
        summary.setPrefWidth(380);
        Label sumTitle = new Label("In plain words");
        sumTitle.setStyle("-fx-font-size: 11px; -fx-font-weight: bold; -fx-text-fill: " + MUTED + ";");
        summary.getChildren().addAll(sumTitle,
            fact(GREEN, caught + " of " + realTotal, "real vulnerabilities caught"),
            fact(missed == 0 ? GREEN : RED, String.valueOf(missed), "real vulnerabilities dismissed as false positives"
                + (toReview > 0 ? " (+" + toReview + " sent to REVIEW)" : "")),
            fact(GREEN, dismissed + " of " + fpTotal, "false positives correctly dismissed"),
            fact(falseAlarm == 0 ? GREEN : AMBER, String.valueOf(falseAlarm),
                "false positives wrongly escalated as real bugs"),
            fact(MUTED, String.valueOf(m.predictedCount(Verdict.REVIEW)), "findings sent to REVIEW"));

        // Confusion matrix
        VBox matrixCard = new VBox(8);
        matrixCard.setPadding(new Insets(16, 20, 16, 20));
        matrixCard.setStyle(cardStyle());
        Label mTitle = new Label("Confusion matrix  ·  rows = your verdict, columns = the model's verdict");
        mTitle.setStyle("-fx-font-size: 11px; -fx-font-weight: bold; -fx-text-fill: " + MUTED + ";");
        matrixCard.getChildren().addAll(mTitle, matrixGrid(m));

        HBox top = new HBox(16, summary, matrixCard);
        top.setAlignment(Pos.TOP_LEFT);
        HBox.setHgrow(matrixCard, Priority.ALWAYS);

        // Verdict mix
        HBox mix = new HBox(16,
            verdictDistCard("Your manual verdicts", m.trueCount(Verdict.TP), m.trueCount(Verdict.FP),
                m.trueCount(Verdict.REVIEW), m.n()),
            verdictDistCard("This model's verdicts", m.predictedCount(Verdict.TP), m.predictedCount(Verdict.FP),
                m.predictedCount(Verdict.REVIEW), m.n()));
        mix.getChildren().forEach(n -> HBox.setHgrow(n, Priority.ALWAYS));

        detailArea.getChildren().addAll(title, top, mix, scannerPane(row));
    }

    private HBox fact(String color, String big, String text) {
        Label b = new Label(big);
        b.setMinWidth(78);
        b.setStyle("-fx-font-size: 15px; -fx-font-weight: bold; -fx-font-family: 'Courier New'; "
            + "-fx-text-fill: " + color + ";");
        Label t = new Label(text);
        t.setWrapText(true);
        t.setStyle("-fx-font-size: 12px; -fx-text-fill: " + TEXT + ";");
        HBox h = new HBox(8, b, t);
        h.setAlignment(Pos.CENTER_LEFT);
        return h;
    }

    private GridPane matrixGrid(ClassificationMetrics m) {
        GridPane grid = new GridPane();
        grid.setHgap(4); grid.setVgap(4);
        ColumnConstraints first = new ColumnConstraints(150);
        grid.getColumnConstraints().add(first);

        Verdict[] vs = {Verdict.TP, Verdict.FP, Verdict.REVIEW};
        String[] names = {"TP", "FP", "REVIEW"};
        String[] colors = {GREEN, RED, AMBER};

        grid.add(gridHead(""), 0, 0);
        for (int j = 0; j < 3; j++) grid.add(gridHead("Model: " + names[j]), j + 1, 0);
        grid.add(gridHead("Total"), 4, 0);
        for (int i = 0; i < 3; i++) {
            Label rowHead = gridHead("You: " + names[i]);
            rowHead.setAlignment(Pos.CENTER_LEFT);
            grid.add(rowHead, 0, i + 1);
            for (int j = 0; j < 3; j++) {
                boolean diag = i == j;
                Label cell = new Label(String.valueOf(m.count(vs[i], vs[j])));
                cell.setPrefSize(96, 44);
                cell.setAlignment(Pos.CENTER);
                cell.setStyle("-fx-font-size: 18px; -fx-font-weight: bold; -fx-font-family: 'Courier New'; "
                    + "-fx-background-radius: 6; "
                    + "-fx-background-color: " + (diag ? lighten(colors[i]) : SURFACE) + "; "
                    + "-fx-text-fill: " + (diag ? colors[i] : TEXT) + ";");
                grid.add(cell, j + 1, i + 1);
            }
            grid.add(gridTotal(m.trueCount(vs[i])), 4, i + 1);
        }
        grid.add(gridHead("Total"), 0, 4);
        for (int j = 0; j < 3; j++) grid.add(gridTotal(m.predictedCount(vs[j])), j + 1, 4);
        grid.add(gridTotal(m.n()), 4, 4);
        return grid;
    }

    private Label gridHead(String text) {
        Label l = new Label(text);
        l.setPrefSize(96, 28);
        l.setAlignment(Pos.CENTER);
        l.setStyle("-fx-font-size: 11px; -fx-font-weight: bold; -fx-text-fill: " + MUTED + ";");
        return l;
    }

    private Label gridTotal(int v) {
        Label l = new Label(String.valueOf(v));
        l.setPrefSize(96, 28);
        l.setAlignment(Pos.CENTER);
        l.setStyle("-fx-font-size: 12px; -fx-font-weight: bold; -fx-text-fill: " + TEXT + ";");
        return l;
    }

    private VBox verdictDistCard(String title, long tp, long fp, long review, long total) {
        VBox card = new VBox(10);
        card.setPadding(new Insets(16, 20, 16, 20));
        card.setStyle(cardStyle());
        Label titleLbl = new Label(title);
        titleLbl.setStyle("-fx-font-size: 12px; -fx-font-weight: bold; -fx-text-fill: " + TEXT + ";");
        card.getChildren().add(titleLbl);

        String[] labels = {"True positive (TP)", "False positive (FP)", "Needs review"};
        long[] counts = {tp, fp, review};
        String[] colors = {RED, GREEN, AMBER};
        for (int i = 0; i < 3; i++) {
            Label nameLbl = new Label(labels[i]);
            nameLbl.setStyle("-fx-font-size: 12px; -fx-text-fill: " + TEXT + ";");
            nameLbl.setMinWidth(130);
            double p = total > 0 ? (double) counts[i] / total : 0;
            ProgressBar bar = new ProgressBar(p);
            bar.setMaxWidth(Double.MAX_VALUE);
            bar.setPrefHeight(12);
            bar.setStyle("-fx-accent: " + colors[i] + ";");
            HBox.setHgrow(bar, Priority.ALWAYS);
            Label cnt = new Label(counts[i] + (total > 0 ? "  (" + String.format("%.0f%%", p * 100) + ")" : ""));
            cnt.setMinWidth(78);
            cnt.setStyle("-fx-font-size: 11px; -fx-text-fill: " + MUTED + ";");
            HBox r = new HBox(10, nameLbl, bar, cnt);
            r.setAlignment(Pos.CENTER_LEFT);
            card.getChildren().add(r);
        }
        return card;
    }

    // ── Per-scanner (collapsed) ────────────────────────────────────────────

    private TitledPane scannerPane(Row row) {
        Map<Long, Finding> byId = findings.stream().collect(Collectors.toMap(Finding::getId, f -> f, (a, b) -> a));
        Map<Long, ManualReview> reviews = ctx.reviewRepo().findAll().stream()
            .filter(mr -> byId.containsKey(mr.getFindingId()))
            .collect(Collectors.toMap(ManualReview::getFindingId, r -> r, (a, b) -> b));

        Map<String, List<Verdict[]>> pairs = new TreeMap<>();
        for (LlmResult lr : row.latest().values()) {
            ManualReview mr = reviews.get(lr.getFindingId());
            Finding f = byId.get(lr.getFindingId());
            if (mr == null || f == null) continue;
            pairs.computeIfAbsent(f.getSource().name(), k -> new ArrayList<>())
                 .add(new Verdict[]{mr.getVerdict(), lr.getLlmVerdict()});
        }

        GridPane g = new GridPane();
        g.setHgap(28); g.setVgap(8);
        g.setPadding(new Insets(12, 8, 8, 8));
        String[] heads = {"Scanner", "Compared", "TP recall", "TP precision", "FP agreement", "Accuracy"};
        for (int i = 0; i < heads.length; i++) {
            Label h = new Label(heads[i]);
            h.setStyle("-fx-font-size: 11px; -fx-font-weight: bold; -fx-text-fill: " + MUTED + ";");
            g.add(h, i, 0);
        }
        int r = 1;
        for (Map.Entry<String, List<Verdict[]>> e : pairs.entrySet()) {
            ClassificationMetrics sm = ClassificationMetrics.of(
                e.getValue().stream().map(p -> p[0]).toList(),
                e.getValue().stream().map(p -> p[1]).toList());
            String[] vals = {e.getKey(), String.valueOf(sm.n()),
                pctOrDash(sm.recall(Verdict.TP)),
                sm.predictedCount(Verdict.TP) == 0 ? "—" : pctOrDash(sm.precision(Verdict.TP)),
                pctOrDash(sm.recall(Verdict.FP)), pctOrDash(sm.accuracy())};
            for (int i = 0; i < vals.length; i++) {
                Label v = new Label(vals[i]);
                v.setStyle("-fx-font-size: 12px; -fx-text-fill: " + TEXT + ";"
                    + (i == 0 ? " -fx-font-weight: bold;" : " -fx-font-family: 'Courier New';"));
                g.add(v, i, r);
            }
            r++;
        }
        if (pairs.isEmpty()) {
            g.add(new Label("No reviewed findings for this row."), 0, 1);
        }

        TitledPane pane = new TitledPane("Results by scanner (for the selected row)", g);
        pane.setExpanded(false);
        pane.setStyle("-fx-font-size: 12px;");
        return pane;
    }

    private static String pctOrDash(double v) {
        return Double.isNaN(v) ? "—" : String.format("%.1f%%", v * 100);
    }

    // ── Export ─────────────────────────────────────────────────────────────

    /** Result filter for the row selected in the table, so exports match what is on screen. */
    private java.util.function.Predicate<LlmResult> selectedModelFilter() {
        if (selectedRow == null) return null;
        String key = selectedRow.key();
        return r -> key.equals(voterKey(r));
    }

    private RunItem requireRealRun() {
        RunItem selected = runSelector.getValue();
        if (selected == null || selected.isAll()) {
            statusLabel.setText("Pick a single run (not \"All runs\") for this action.");
            return null;
        }
        return selected;
    }

    private void exportJson() {
        RunItem selected = requireRealRun();
        if (selected == null) return;

        FileChooser fc = new FileChooser();
        fc.setTitle("Save JSON Export");
        fc.setInitialFileName("evaluation_report.json");
        fc.getExtensionFilters().add(new FileChooser.ExtensionFilter("JSON", "*.json"));
        File file = fc.showSaveDialog(null);

        if (file != null) {
            EvaluationReport report = calculator.compute(
                selected.run.getId(), ctx.llmRepo(), ctx.reviewRepo(), ctx.evalRepo(),
                validFindingIds(), selectedModelFilter());
            try {
                new JsonExporter().export(report, file.getAbsolutePath());
                statusLabel.setText("Exported JSON to: " + file.getAbsolutePath());
            } catch (Exception e) {
                statusLabel.setText("Export failed: " + e.getMessage());
            }
        }
    }

    private void exportCsv() {
        RunItem selected = requireRealRun();
        if (selected == null) return;

        FileChooser fc = new FileChooser();
        fc.setTitle("Save CSV Export");
        fc.setInitialFileName("triage_results.csv");
        fc.getExtensionFilters().add(new FileChooser.ExtensionFilter("CSV", "*.csv"));
        File file = fc.showSaveDialog(null);

        if (file != null) {
            try {
                new CsvExporter().export(
                    selected.run.getId(), ctx.llmRepo(), ctx.reviewRepo(),
                    ctx.findingRepo(), file.getAbsolutePath());
                statusLabel.setText("Exported CSV to: " + file.getAbsolutePath());
            } catch (Exception e) {
                statusLabel.setText("Export failed: " + e.getMessage());
            }
        }
    }

    private void exportHtmlReport() {
        RunItem selected = requireRealRun();
        if (selected == null) return;

        FileChooser fc = new FileChooser();
        fc.setTitle("Save HTML Report");
        fc.setInitialFileName("vulntriage_report.html");
        fc.getExtensionFilters().add(new FileChooser.ExtensionFilter("HTML Report", "*.html"));
        File file = fc.showSaveDialog(null);
        if (file == null) return;

        Set<Long> validIds = validFindingIds();
        List<Finding> allFindings = findings;

        Map<Long, ManualReview> reviewMap = ctx.reviewRepo().findAll().stream()
            .filter(mr -> validIds.contains(mr.getFindingId()))
            .collect(Collectors.toMap(ManualReview::getFindingId, r -> r, (a, b) -> b));

        Map<Long, LlmResult> llmMap = allFindings.stream()
            .map(f -> ctx.llmRepo().findByFindingId(f.getId()))
            .filter(Optional::isPresent)
            .map(Optional::get)
            .collect(Collectors.toMap(LlmResult::getFindingId, l -> l, (a, b) -> b));

        EvaluationReport report = calculator.compute(
            selected.run.getId(), ctx.llmRepo(), ctx.reviewRepo(), ctx.evalRepo(), validIds, selectedModelFilter());

        try {
            new HtmlReportExporter().export(
                selected.run.getName(), report, allFindings, reviewMap, llmMap,
                ctx.llmRepo().findAll(),
                file.getAbsolutePath());
            statusLabel.setText("Report saved to: " + file.getAbsolutePath());
        } catch (Exception e) {
            statusLabel.setText("Export failed: " + e.getMessage());
        }
    }

    // ── Delete ─────────────────────────────────────────────────────────────

    private void deleteSelectedRun() {
        RunItem selected = requireRealRun();
        if (selected == null) return;

        Alert confirm = new Alert(Alert.AlertType.WARNING);
        confirm.setTitle("Delete Evaluation Run");
        confirm.setHeaderText("Permanently delete \"" + selected.run.getName() + "\"?");
        confirm.setContentText(
            "This will permanently delete the evaluation run along with all its LLM results "
            + "and sample data. This cannot be undone.");
        confirm.getButtonTypes().setAll(
            new ButtonType("Delete Permanently", ButtonBar.ButtonData.OK_DONE),
            ButtonType.CANCEL
        );

        confirm.showAndWait().ifPresent(response -> {
            if (response.getButtonData() == ButtonBar.ButtonData.OK_DONE) {
                ctx.evalRepo().deleteById(selected.run.getId());
                selectedRow = null;
                loadRuns();
                statusLabel.setText("Deleted \"" + selected.run.getName() + "\".");
            }
        });
    }

    // ── Helpers ────────────────────────────────────────────────────────────

    /** Thin border instead of a blurred drop shadow: shadows made scrolling stutter on busy screens. */
    private static String cardStyle() {
        return "-fx-background-color: " + CARD + "; -fx-background-radius: 10; "
            + "-fx-border-color: " + BORDER + "; -fx-border-radius: 10; -fx-border-width: 1;";
    }

    private String lighten(String hex) {
        if (hex.equals(GREEN)) return GREEN_BG;
        if (hex.equals(RED))   return RED_BG;
        if (hex.equals(AMBER)) return AMBER_BG;
        if (hex.equals(BLUE))  return BLUE_BG;
        return NEUTRAL_BG;
    }

    // ── Inner types ────────────────────────────────────────────────────────

    private static final DateTimeFormatter WHEN = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    /** A run in the selector; {@code run == null} is the "All runs" entry. */
    private static final class RunItem {
        final EvaluationRun run;
        private final long models;
        RunItem(EvaluationRun run, long models) { this.run = run; this.models = models; }
        static RunItem all() { return new RunItem(null, 0); }
        boolean isAll() { return run == null; }
        @Override public String toString() {
            if (run == null) return "All runs (compare every model)";
            String when = run.getCreatedAt() == null ? "" : "  ·  " + run.getCreatedAt().format(WHEN);
            return run.getName() + when + "  ·  " + models + (models == 1 ? " model" : " models");
        }
    }
}
