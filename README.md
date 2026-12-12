# VulnTriage

**AI-Assisted Vulnerability Triage and Prioritisation System**

A desktop application that combines static analysis (Semgrep, Trivy, Gitleaks, CodeQL, SonarQube) with
LLM-assisted triage to reduce manual review effort for security findings.
Supports multiple LLM backends (Ollama, OpenAI, Anthropic Claude, Google Gemini, DeepSeek),
multiple independent project databases, configurable scan workflows, versioned prompt templates,
multi-model ensemble voting, and evaluation metrics comparing LLM verdicts against manual ground truth
across multiple prompt versions.

Built with Java 17, JavaFX 21, and SQLite.

---

## Quick Start — Pre-built Bundle (No Build Required)

Download **VulnTriage.zip** from this repository and extract it.

**Windows:** double-click **VulnTriage-run.bat** to launch.

**Linux:** open a terminal in the extracted folder and run:
```bash
chmod +x VulnTriage-run.sh
./VulnTriage-run.sh
```

Both launchers use relative paths and pick up `JAVA_HOME` automatically (or fall back to `java`/`javaw` on your PATH).
JavaFX 21 is bundled inside the zip — no separate JavaFX install needed.
You need **Java 17+** on your system. Get it at https://adoptium.net if you don't have it.

For LLM triage you need either **Ollama** (local, free) or an API key for OpenAI, Anthropic, Gemini, or DeepSeek.
You also need the scanners you want to use (Semgrep, Trivy, etc.).

---

## Requirements

| Tool | Version | Install |
|------|---------|---------|
| Java | 17+ | https://adoptium.net |
| Maven | 3.8+ | https://maven.apache.org |
| Semgrep | Latest | `pip install semgrep` |
| Trivy | Latest | https://trivy.dev |
| Gitleaks | Latest | https://github.com/gitleaks/gitleaks |
| CodeQL | Latest | https://codeql.github.com |
| SonarQube | Latest | https://www.sonarsource.com/products/sonarqube |
| Ollama | Latest (optional) | https://ollama.ai |

Semgrep and Trivy are the default scanners. Gitleaks, CodeQL, and SonarQube are optional and used via workflows or direct scan config.
Ollama is optional — you can use any supported cloud LLM provider instead (configured in Settings).

---

## Quick Start

```bash
# 1. Clone the repository
git clone https://github.com/MaheshNair1999/VulnTriage.git
cd VulnTriage

# 2. Run the application
mvn javafx:run
```

For LLM triage, either:
- **Ollama (local):** `ollama pull qwen3:8b` then `ollama serve`
- **Cloud provider:** open Settings, select your provider (OpenAI / Anthropic / Gemini / DeepSeek), and enter your API key

On first launch a project selector appears. Create a new project (`.db` file) or open an existing one. Projects are stored in the `projects/` folder by default.

---

## Usage

### Step 1 — Select or Create a Project
At startup, choose an existing `.db` file or click **+ New Project** to create one.
Projects are fully independent — each has its own repositories, findings, reviews, triage runs, and prompt templates.
Click the project badge in the sidebar at any time to switch projects.

### Step 2 — Add a Repository
Click **Repositories** → **Add Repository** → browse to a local code folder.

To clone directly from GitHub, click **Clone from GitHub**, paste a GitHub URL, and optionally click **Fetch Tags** to pick a specific release or version tag. The repository is cloned into a folder you choose and registered automatically. The version/tag is stored and shown in the repository table.

Press **Delete** with a repository selected to remove it.
Removing a repository hides it from the list but preserves all its findings.

### Step 3 — Scan
Select a repository and click **Scan Selected**, or use a **Workflow** to automate the full pipeline.
Semgrep runs the `p/security-audit` ruleset by default. Trivy scans dependencies for CVEs.
Findings are deduplicated via fingerprint — re-scanning the same repo won't create duplicates.

Supported scanners:

| Scanner | What it finds |
|---------|--------------|
| Semgrep | Static code vulnerabilities (SAST) |
| Trivy | Dependency CVEs and misconfiguration |
| Gitleaks | Hardcoded secrets and credentials |
| CodeQL | Deep semantic code analysis |
| SonarQube | Code quality and security issues (requires running SonarQube server) |

### Step 4 — Browse Findings
Click **Findings** to view all findings in a table.
Filter by scanner, severity, category, or repository using the dropdowns and search bar.
**Double-click** any row to open a popup with the full finding details, code snippet, and scanner badge.
Press **Delete** with a row selected to remove the finding.

### Step 5 — Review
Click **Review** to manually label findings one at a time.
The view resumes from the last unreviewed finding automatically.
A scanner badge (colour-coded by tool) is shown alongside the severity and category for each finding.
A `#N of M` counter in the top-right matches the `#` column in the Findings page for cross-reference.

If the current finding has LLM triage results, an **LLM Assessments** panel appears on the right showing each model's verdict, confidence, reasoning, and remediation for reference while you review.

| Key | Action |
|-----|--------|
| `T` | True Positive |
| `F` | False Positive |
| `R` | Needs Review |
| `←` | Go back |
| `→` | Skip |
| `Esc` | Leave notes field |

Type a number in the **# go to** field and press Enter to jump directly to that finding.

### Step 6 — Manage Prompt Templates
Click **Prompts** to create and manage versioned LLM triage prompts.
Each template has a name, version string (e.g. `v1.0`, `v2.0`), and a body supporting these placeholders:

| Placeholder | Replaced with |
|-------------|--------------|
| `{{rule_id}}` | Finding rule identifier |
| `{{severity}}` | Finding severity level |
| `{{file_path}}` | File path where the issue was detected |
| `{{line_number}}` | Line number of the flagged code |
| `{{message}}` | Scanner message / description |
| `{{code_snippet}}` | Code snippet around the flagged line |
| `{{source_context}}` | Extended file context window (30 header lines + 80 before/after) |

Navigating away with unsaved changes prompts to save or discard.
Switching between templates while editing correctly saves the current template, not the one being navigated to.

### Step 7 — Triage
Click **Triage** to run an LLM triage pass on a filtered subset of findings.

**LLM Backend** — the active provider and model are shown at the top of the left panel. Click **Check Connection** to verify. To change the provider, go to **Settings**.

**Filter Criteria** — narrow down findings by scanner, repository, rule pattern, and severity, then click **Preview Matches** to see the matched set before committing to a run.

**Triage Config** — select a prompt template, enter a run name, and optionally set a repos base path if the prompt uses `{{source_context}}`.

**Resume support** — triage is crash-safe and version-aware. If a run is interrupted and restarted with the same run name (and force re-triage unchecked), only findings not yet triaged with that prompt version **and model** are processed. Multiple models can triage the same findings independently, enabling ensemble experiments.

**Force re-triage** — when checked, existing results for the selected prompt version are deleted before the run (other versions and models are unaffected).

Results appear in the right panel as they are processed. Double-click any row for full reasoning, remediation, and code snippet.

### Step 8 — Triage Results
Click **Triage Results** for a read-only view of all saved LLM results across every run and prompt version.
Filter by version or repository using the dropdowns. Double-click any row for full details.
Use this view to compare what different prompt versions decided for the same findings without re-running anything.

### Step 9 — Ensemble Voting
Click **Ensemble** to combine verdicts from multiple LLM voters and find the best performing combination.

**Voters** — a voter is a `(model, prompt_version)` pair. Tick the voters to include from the list of models and prompt versions that have results.

**Auto-close level** — set the safe auto-close confidence threshold; findings the ensemble is confident are FPs can be automatically closed without manual review.

**Run** — the analysis runs on a background thread. Only findings that every selected voter has triaged are compared (complete cases).

**Methods:**

| Method | Description |
|--------|-------------|
| Always-FP baseline | Predicts every finding as FP — benchmark only |
| Single voters | Each voter scored individually |
| Correlation-aware vote | Shrinkage LDA on one-hot votes; models voter correlation so near-identical models aren't double-counted |
| Calibrated soft vote | Log-linear pool of token probabilities with per-model trust weights; only available when all findings have token probabilities |

All trained methods use **stratified 5-fold cross-validation (seed 42)** — trained methods never see the finding they predict. Results are ranked by **MCC** (Matthews Correlation Coefficient), not accuracy, since on this data a naive always-FP classifier reaches ~93% accuracy.

**Safe auto-close** uses conformal prediction — the cut-off is learned from out-of-sample calibration TPs at the selected risk level (5/10/20%, default 10%). Nothing is auto-closed if the sample is too small to guarantee the target coverage.

**Export Report** — writes `report.html` (self-contained with inline SVG, light/dark), `predictions.csv` (out-of-fold verdict + FP score per finding), and `summary.json` into a timestamped folder and opens the HTML automatically.

### Step 10 — Workflows (optional)
Click **Workflows** to define and run automated pipelines combining scan, filter, sample, triage, and report steps.
Each step is configurable (scanner type, ruleset, sample size, model, run name).
Steps can be reordered by dragging. The workflow indicator in the sidebar shows when a workflow is running.
Double-click the JSON preview panel to open an expanded view.

**Supported workflow step types:**

```json
{ "type": "scan",   "scanner": "semgrep",   "ruleset": "p/security-audit" }
{ "type": "scan",   "scanner": "trivy" }
{ "type": "scan",   "scanner": "gitleaks" }
{ "type": "scan",   "scanner": "codeql" }
{ "type": "scan",   "scanner": "sonarqube", "sonar_url": "http://localhost:9000", "sonar_token": "..." }
{ "type": "filter", "condition": "severity >= WARNING" }
{ "type": "sample", "size": "1000" }
{ "type": "triage", "model": "qwen3:8b", "run_name": "My Run" }
{ "type": "score" }
{ "type": "report" }
```

### Step 11 — Evaluate
Click **Evaluate**, select a run (or "All runs"), and explore the results.

**Run picker** — sorted newest first, showing date and model count. Select a single run to enable Export and Delete.

**Comparison table** — one row per `model @ prompt version`. Columns: TP Recall, TP Precision, FP Agreement, Accuracy, MCC. Ensemble rows are tagged and listed after single models. The best value in each column is highlighted green. A **shared findings** checkbox restricts all rows to the common finding set when different models triaged different subsets.

**Detail panel** — click any row for a plain-language summary, confusion matrix, and verdict distribution bars.

**Scanner breakdown** — collapsed table showing per-tool finding counts, triaged counts, verdict distributions, and agreement rate for the selected model.

**Export as HTML** — generates a full report including cover page, key metrics, per-version evaluation, scanner breakdown, and an **All Findings** table. Requires a single run to be selected.

**Export as JSON / CSV** — machine-readable export of all evaluation metrics and results.

---

## Design Patterns

| Pattern | Where used |
|---------|-----------|
| Strategy | `TriageStrategy` — swap LLM backend without changing pipeline |
| Adapter | `ScannerAdapter` — uniform interface for all five scanners |
| Factory | `ScannerFactory`, `WorkflowStepFactory` — create correct adapter/stage from config |
| Repository | `FindingRepository`, `LlmResultRepository`, `EnsembleDataReader`, etc. — abstracts all DB access |
| Chain of Responsibility | `PipelineStage` — scan → filter → sample → triage → score → report |
| Observer | `PipelineObserver` — progress events to logger and UI |
| Singleton | `AppContext`, `SQLiteConnection` — single shared instance per project session |
| Decorator | `CachingFindingRepository` — per-repository in-memory cache over the SQLite implementation |
| Composite | Filter expression AST — complex filter rules built from simple predicates |
| Command | `AssignVerdictCommand` + `CommandHistory` — undo stack (cap 50) for manual reviews |

---

## Project Structure

```
src/main/java/com/vulntriage/
├── app/          Application entry point and AppContext
├── config/       AppConfig, ScanConfig, GlobalPrefs, ThemeColors
├── domain/       Entity classes (Finding, LlmResult, PromptTemplate, EvaluationRun, ...) and enums
├── ensemble/     Multi-model voting engine — Methods, CrossValidation, EnsembleAnalysis,
│                 ClassificationMetrics, Statistics, AutoClosePolicy, EnsembleReportWriter
├── evaluation/   ConfusionMatrix, MetricsCalculator, EvaluationReport, RiskScorer
├── event/        Observer pattern (PipelineEvent, PipelineObserver)
├── experiment/   Standalone experiment runners (context window study, etc.)
├── export/       HtmlReportExporter (multi-version), JsonExporter, CsvExporter
├── filter/       Filter expression parser and rule engine
├── normaliser/   FindingNormaliser, DuplicateDetector
├── pipeline/     PipelineOrchestrator, WorkflowParser, WorkflowStepFactory, stage chain
├── repository/   Repository interfaces + SQLite implementations (incl. EnsembleDataReader)
├── sampling/     StratifiedSampler (seeded, reproducible)
├── scanner/      ScannerAdapter, SemgrepAdapter, TrivyAdapter, GitleaksAdapter,
│                 CodeQLAdapter, SonarQubeAdapter, ScannerFactory
├── triage/       TriageStrategy, OllamaTriageStrategy, CloudTriageStrategy, MockTriageStrategy,
│                 PromptBuilder, SourcePathResolver
└── ui/           JavaFX screens
    ├── dashboard/    Summary statistics with per-scanner breakdown
    ├── ensemble/     Multi-model ensemble voting screen
    ├── findings/     Filterable findings browser with double-click popup
    ├── prompts/      Versioned prompt template editor with navigation guard
    ├── repository/   Repository management with GitHub clone support
    ├── review/       Manual review with scanner badge (keyboard-driven)
    ├── triage/       Triage (active runner) + Triage Results (read-only viewer)
    ├── workflow/     Workflow builder and runner
    ├── evaluation/   Metrics, confusion matrix, multi-version comparison, scanner breakdown
    └── settings/     LLM provider and application settings
```

---

## Demo

**`VulnTriage-Demo.mp4`** (repo root, 3:10, 1080p) — full walkthrough from repository scan through triage, manual review, and ensemble evaluation. Recorded from a sanitised project database with real Evaluate/Ensemble numbers visible.

**`VulnTriage-Presentation.pptx`** (repo root, 25 slides) — project overview deck with screenshot slides of every major screen.

---

## Running Tests

```bash
mvn test
```

302 tests covering all backend layers: evaluation metrics, CVSS scoring, ensemble methods and cross-validation, logprobs extraction, caching decorator, Command pattern/undo, parallel scan coordinator, pipeline integration, scanners, triage, filter rules, sampling, workflow, repository, and source path resolution. UI is tested manually by running the app.

---

## Authors

**Mahesh Nair · Zeynep Zirek** — Cybersecurity BSc Thesis 2026

Supervisors: Prof. Francesco La Rosa · Prof. Pierluigi Dell'Acqua
