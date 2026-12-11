package com.vulntriage.app;

import com.vulntriage.config.AppConfig;
import com.vulntriage.config.GlobalPrefs;
import com.vulntriage.config.ThemeColors;
import com.vulntriage.repository.CachingFindingRepository;
import com.vulntriage.repository.api.WorkflowRepository;
import com.vulntriage.repository.api.PromptTemplateRepository;
import com.vulntriage.repository.api.FinalReviewRepository;
import com.vulntriage.repository.sqlite.SQLiteWorkflowRepository;
import com.vulntriage.repository.sqlite.SQLitePromptTemplateRepository;
import com.vulntriage.repository.sqlite.SQLiteFinalReviewRepository;
import com.vulntriage.repository.api.*;
import com.vulntriage.repository.sqlite.*;
import com.vulntriage.triage.api.TriageStrategy;
import com.vulntriage.triage.cloud.CloudTriageStrategy;
import com.vulntriage.triage.cloud.LlmProvider;
import com.vulntriage.triage.mock.MockTriageStrategy;
import com.vulntriage.triage.ollama.OllamaTriageStrategy;

/**
 * Application-wide service locator.
 *
 * Holds singleton instances of all repositories and services.
 * UI controllers get their dependencies from here rather than
 * instantiating them directly — makes testing easier and keeps
 * the dependency graph explicit.
 *
 * In a larger application this would be replaced by a DI framework
 * (Spring, Guice). For this project a manual singleton is appropriate.
 */
public class AppContext {

    private static AppContext instance;

    // ── Repositories ───────────────────────────────────────────────────────
    private final RepositoryRepo           repositoryRepo;
    private final FindingRepository        findingRepo;
    private final ScanRunRepository        scanRunRepo;
    private final ManualReviewRepository   reviewRepo;
    private final LlmResultRepository      llmRepo;
    private final EvaluationRepository     evalRepo;
    private final WorkflowRepository       workflowRepo;
    private final PromptTemplateRepository promptTemplateRepo;
    private final FinalReviewRepository    finalReviewRepo;

    // ── Services ───────────────────────────────────────────────────────────
    private TriageStrategy triageStrategy;

    // ── Config ─────────────────────────────────────────────────────────────
    private String ollamaUrl;
    private String ollamaModel;

    private AppContext() {
        repositoryRepo     = new SQLiteRepositoryRepo();
        findingRepo        = new CachingFindingRepository(new SQLiteFindingRepository());
        scanRunRepo        = new SQLiteScanRunRepository();
        reviewRepo         = new SQLiteManualReviewRepository();
        llmRepo            = new SQLiteLlmResultRepository();
        evalRepo           = new SQLiteEvaluationRepository();
        workflowRepo       = new SQLiteWorkflowRepository();
        promptTemplateRepo = new SQLitePromptTemplateRepository();
        finalReviewRepo    = new SQLiteFinalReviewRepository();
        setTriageStrategy(new MockTriageStrategy()); // safe default — switch to Ollama in Settings

        // Load persisted settings
        AppConfig cfg = AppConfig.getInstance();
        ollamaUrl   = cfg.getOllamaUrl();
        ollamaModel = cfg.getOllamaModel();

        // Load and apply persisted theme (global prefs, not per-project DB)
        boolean dark = GlobalPrefs.isDarkMode();
        ThemeColors.apply(dark);
        darkMode.set(dark);

        // Restore the previously saved provider (Ollama or cloud) on startup
        LlmProvider savedProvider = cfg.getActiveProvider();
        if (savedProvider == LlmProvider.OLLAMA) {
            setTriageStrategy(new OllamaTriageStrategy(ollamaUrl, ollamaModel));
        } else {
            String apiKey = cfg.getLlmApiKey();
            String model  = cfg.getLlmModel();
            setTriageStrategy(new CloudTriageStrategy(savedProvider, apiKey, model));
        }
    }

    public static synchronized AppContext getInstance() {
        if (instance == null) instance = new AppContext();
        return instance;
    }

    /** Clear the singleton so the next getInstance() re-initialises against the current DB. */
    public static synchronized void reset() {
        instance = null;
    }

    // ── Repository accessors ───────────────────────────────────────────────

    public RepositoryRepo           repositoryRepo()     { return repositoryRepo; }
    public FindingRepository        findingRepo()        { return findingRepo; }
    public ScanRunRepository        scanRunRepo()        { return scanRunRepo; }
    public ManualReviewRepository   reviewRepo()         { return reviewRepo; }
    public LlmResultRepository      llmRepo()            { return llmRepo; }
    public EvaluationRepository     evalRepo()           { return evalRepo; }
    public WorkflowRepository       workflowRepo()       { return workflowRepo; }
    public PromptTemplateRepository promptTemplateRepo() { return promptTemplateRepo; }
    public FinalReviewRepository    finalReviewRepo()    { return finalReviewRepo; }

    /** Flush the WAL into the main .db file after a bulk write (see CLAUDE.md, WAL mode). */
    public void flushDatabase() {
        com.vulntriage.repository.sqlite.SQLiteConnection.getInstance().checkpoint();
    }

    /** Read-only access for the ensemble analysis, over the open project's shared connection. */
    public com.vulntriage.repository.api.EnsembleDataReader ensembleDataReader() {
        return new com.vulntriage.repository.sqlite.SQLiteEnsembleDataReader();
    }

    // ── Triage strategy ────────────────────────────────────────────────────

    public TriageStrategy triageStrategy() { return triageStrategy; }

    /**
     * Name of the active model; changes whenever Settings switches provider or model, so screens
     * that stay alive between visits (e.g. Triage) can bind to it instead of showing a stale name.
     */
    private final javafx.beans.property.StringProperty triageModelName =
        new javafx.beans.property.SimpleStringProperty();

    public javafx.beans.property.ReadOnlyStringProperty triageModelNameProperty() { return triageModelName; }

    private void setTriageStrategy(TriageStrategy strategy) {
        this.triageStrategy = strategy;
        triageModelName.set(strategy.getModelName());
    }

    /** Switch to real Ollama — called from Settings screen */
    public void enableOllama(String url, String model) {
        String cleanUrl = url.endsWith("/") ? url.replaceAll("/+$", "") : url;
        this.ollamaUrl   = cleanUrl;
        this.ollamaModel = model;
        setTriageStrategy(new OllamaTriageStrategy(cleanUrl, model));
        AppConfig.getInstance().saveOllamaSettings(cleanUrl, model);
    }

    /** Switch to a cloud LLM provider (OpenAI, Anthropic, Gemini, DeepSeek) */
    public void enableCloudProvider(LlmProvider provider, String apiKey, String model) {
        setTriageStrategy(new CloudTriageStrategy(provider, apiKey, model));
        AppConfig.getInstance().saveCloudProviderSettings(provider, apiKey, model);
    }

    /** Switch back to mock — useful during development/testing */
    public void enableMock() {
        setTriageStrategy(new MockTriageStrategy());
    }

    // ── Triage state (per-repo; aggregate property drives sidebar indicator) ─
    private final java.util.Set<Long> triagingRepos =
        java.util.Collections.synchronizedSet(new java.util.HashSet<>());
    private final javafx.beans.property.BooleanProperty triageRunning =
        new javafx.beans.property.SimpleBooleanProperty(false);

    public javafx.beans.property.BooleanProperty triageRunningProperty() { return triageRunning; }
    public boolean isTriageRunning()            { return !triagingRepos.isEmpty(); }
    public boolean isTriageRunning(long repoId) { return triagingRepos.contains(repoId); }
    public void setTriageRunning(long repoId, boolean running) {
        if (running) triagingRepos.add(repoId);
        else         triagingRepos.remove(repoId);
        javafx.application.Platform.runLater(() -> triageRunning.set(!triagingRepos.isEmpty()));
    }

    // ── Workflow state ─────────────────────────────────────────────────────
    private final javafx.beans.property.BooleanProperty workflowRunning =
        new javafx.beans.property.SimpleBooleanProperty(false);

    public javafx.beans.property.BooleanProperty workflowRunningProperty() {
        return workflowRunning;
    }
    public boolean isWorkflowRunning() { return workflowRunning.get(); }
    public void setWorkflowRunning(boolean running) {
        javafx.application.Platform.runLater(() -> workflowRunning.set(running));
    }

    // ── Dark mode state ────────────────────────────────────────────────────
    private final javafx.beans.property.BooleanProperty darkMode =
        new javafx.beans.property.SimpleBooleanProperty(false);

    public javafx.beans.property.BooleanProperty darkModeProperty() { return darkMode; }
    public boolean isDarkMode() { return darkMode.get(); }
    public void setDarkMode(boolean dark) {
        ThemeColors.apply(dark);
        GlobalPrefs.saveDarkMode(dark);
        javafx.application.Platform.runLater(() -> darkMode.set(dark));
    }

    // ── Scan state (per-repo; aggregate property drives sidebar indicator) ──
    private final java.util.Set<Long> scanningRepos =
        java.util.Collections.synchronizedSet(new java.util.HashSet<>());
    private final javafx.beans.property.BooleanProperty scanRunning =
        new javafx.beans.property.SimpleBooleanProperty(false);

    public javafx.beans.property.BooleanProperty scanRunningProperty() { return scanRunning; }
    public boolean isScanRunning()            { return !scanningRepos.isEmpty(); }
    public boolean isScanRunning(long repoId) { return scanningRepos.contains(repoId); }
    public void setScanRunning(long repoId, boolean running) {
        if (running) scanningRepos.add(repoId);
        else         scanningRepos.remove(repoId);
        javafx.application.Platform.runLater(() -> scanRunning.set(!scanningRepos.isEmpty()));
    }

    // ── Clone state ────────────────────────────────────────────────────────
    private final javafx.beans.property.BooleanProperty cloningRunning =
        new javafx.beans.property.SimpleBooleanProperty(false);

    public javafx.beans.property.BooleanProperty cloningRunningProperty() {
        return cloningRunning;
    }
    public boolean isCloningRunning() { return cloningRunning.get(); }
    public void setCloningRunning(boolean running) {
        javafx.application.Platform.runLater(() -> cloningRunning.set(running));
    }

    public String getOllamaUrl()   { return ollamaUrl; }
    public String getOllamaModel() { return ollamaModel; }

    // ── Pipeline stop flag (volatile — checked from background threads) ────
    private volatile boolean stopRequested = false;

    public void requestStop()      { stopRequested = true; }
    public void clearStopRequest() { stopRequested = false; }
    public boolean isStopRequested() { return stopRequested; }
}
