package com.vulntriage.ensemble;

import com.vulntriage.domain.enums.Verdict;
import com.vulntriage.repository.api.EnsembleDataReader;
import com.vulntriage.repository.sqlite.SQLiteEnsembleDataReader;

import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.function.Predicate;

/**
 * Command-line ensemble experiment. Reads a VulnTriage project database (read-only), compares
 * every model with several voting ensembles and writes an HTML report, a CSV and a JSON summary.
 *
 * <pre>
 * java -cp vulntriage-1.0.0.jar com.vulntriage.ensemble.EnsembleReportCli --db projects/vulntriage.db
 * </pre>
 *
 * Console output is plain ASCII so it renders the same in a Windows console and a Linux terminal.
 */
public final class EnsembleReportCli {

    static final String USAGE = String.join(System.lineSeparator(),
        "VulnTriage ensemble report",
        "",
        "Usage: ensemble-report --db <project.db> [options]",
        "",
        "  --db <file>          VulnTriage project database (opened read-only)",
        "  --out <dir>          output folder (default: ensemble-report)",
        "  --prompt <versions>  only results for these prompt versions, comma separated (e.g. v1.0)",
        "  --models <names>     only these models, comma separated (e.g. qwen3:8b,llama3.1:8b)",
        "  --voters <list>      exact voters as model@prompt, comma separated (overrides --models/--prompt)",
        "  --folds <n>          cross-validation folds (default 5)",
        "  --seed <n>           random seed (default 42)",
        "  --max-tp-loss <x>    auto-close risk: max chance of dismissing a real TP, 0..1 (default 0.1)",
        "  --bootstrap <n>      bootstrap resamples for confidence intervals (default 1000)",
        "  --include-mock       also use results produced by the mock strategy",
        "  --list               only list the models/prompts found in the database",
        "  --help               show this help");

    private EnsembleReportCli() {}

    public static void main(String[] args) {
        int code = run(args, System.out, System.err);
        if (code != 0) System.exit(code);
    }

    /** @return process exit code: 0 ok, 1 analysis/data error, 2 usage error */
    static int run(String[] args, PrintStream out, PrintStream err) {
        Args a;
        try {
            a = Args.parse(args);
        } catch (IllegalArgumentException e) {
            err.println("Error: " + e.getMessage());
            err.println();
            err.println(USAGE);
            return 2;
        }
        if (a.help) {
            out.println(USAGE);
            return 0;
        }

        EnsembleDataset data;
        try (EnsembleDataReader reader = new SQLiteEnsembleDataReader(a.db)) {
            data = EnsembleDataset.build(reader.readVotes(), reader.readGroundTruth(), reader.readFindingInfo(),
                a.voterFilter(), a.includeMock);
        } catch (RuntimeException e) {
            err.println("Error: " + e.getMessage());
            return 1;
        }

        if (a.list) {
            listVoters(data, out);
            return 0;
        }

        out.println("Database:  " + a.db.toAbsolutePath());
        out.println("Labelled findings: " + data.labelledFindings()
            + "   used (triaged by every model): " + data.samples().size()
            + "   left out: " + data.excludedIncomplete());
        out.println("Ground truth: FP " + data.classCount(Verdict.FP) + ", TP " + data.classCount(Verdict.TP)
            + ", REVIEW " + data.classCount(Verdict.REVIEW));
        out.println("Models:");
        for (Voter v : data.voters()) {
            out.println("  - " + v.id() + "  (" + data.labelledCoverage().get(v) + " labelled findings)");
        }
        if (data.voters().size() < 2) {
            err.println();
            err.println("Error: an ensemble needs at least 2 models, found " + data.voters().size() + ".");
            err.println("Run Targeted Triage with more models first. Models in this database:");
            for (Voter v : data.availableVoters()) err.println("  - " + v.id());
            return 1;
        }

        EnsembleAnalysis.Result result;
        try {
            result = EnsembleAnalysis.run(data,
                new EnsembleAnalysis.Options(a.folds, a.seed, a.maxTpLoss, a.bootstrap));
        } catch (IllegalArgumentException e) {
            err.println();
            err.println("Error: " + e.getMessage());
            if (data.excludedIncomplete() > 0) {
                err.println("Tip: only findings triaged by EVERY selected model are used. "
                    + "Pick models that ran on the same findings (--models / --prompt).");
            }
            return 1;
        }

        try {
            EnsembleReportWriter.writeAll(result, a.out, a.db.getFileName().toString());
        } catch (Exception e) {
            err.println("Error: could not write the report to " + a.out.toAbsolutePath() + ": "
                + (e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName()));
            return 1;
        }

        printSummary(result, out);
        out.println();
        out.println("Report: " + a.out.resolve(EnsembleReportWriter.HTML).toAbsolutePath());
        out.println("Data:   " + a.out.resolve(EnsembleReportWriter.CSV).toAbsolutePath());
        out.println("        " + a.out.resolve(EnsembleReportWriter.JSON).toAbsolutePath());
        return 0;
    }

    private static void listVoters(EnsembleDataset data, PrintStream out) {
        out.println("Models in the database (model@prompt  ->  labelled findings triaged):");
        Map<Voter, Integer> cov = data.labelledCoverage();
        for (Voter v : data.availableVoters()) {
            Integer c = cov.get(v);
            out.println("  " + v.model() + "@" + v.promptVersion() + "  ->  " + (c == null ? "-" : c));
        }
        out.println("Labelled findings: " + data.labelledFindings());
    }

    static void printSummary(EnsembleAnalysis.Result r, PrintStream out) {
        out.println();
        out.println(String.format(Locale.ROOT, "%-38s %8s %8s %8s %8s %8s %12s",
            "Method (" + r.effectiveFolds() + "-fold CV)", "MCC", "macroF1", "balAcc", "TPrec", "TPprec",
            "closed FP/TP"));
        out.println("-".repeat(98));
        for (EnsembleAnalysis.MethodResult m : r.methods()) {
            ClassificationMetrics c = m.metrics();
            String name = ascii(m.spec().name());
            if (name.length() > 38) name = name.substring(0, 37) + "~";
            out.println(String.format(Locale.ROOT, "%-38s %8s %8s %8s %8s %8s %12s",
                name, f(c.mcc()), f(c.macroF1()), f(c.balancedAccuracy()), f(c.recall(Verdict.TP)),
                f(c.precision(Verdict.TP)), m.fpClosed() + "/" + m.tpClosed()));
        }
        EnsembleAnalysis.MethodResult best = r.bestEnsemble();
        EnsembleAnalysis.MethodResult single = r.method(r.bestSingleName());
        out.println();
        double[] d = best.mccDiffVsBestSingle();
        out.println("Ranked by MCC (0 = no better than guessing or always answering FP).");
        out.println("Best single model: " + ascii(single.spec().name()) + "  MCC " + f(single.metrics().mcc()));
        out.println("Best ensemble:     " + ascii(best.spec().name()) + "  MCC " + f(best.metrics().mcc())
            + "  (difference " + f(d[0]) + ", 95% CI " + f(d[1]) + " to " + f(d[2])
            + (d[1] > 0 ? ": better" : ": not reliably better") + ")");
    }

    private static String f(double v) {
        return Double.isNaN(v) ? "-" : String.format(Locale.ROOT, "%.3f", v);
    }

    /** Replaces non-ASCII characters so legacy Windows consoles do not print garbage. */
    static String ascii(String s) {
        StringBuilder b = new StringBuilder(s.length());
        for (char c : s.toCharArray()) {
            if (c == '·') b.append('.');
            else if (c == '–' || c == '—') b.append('-');
            else b.append(c < 128 ? c : '?');
        }
        return b.toString();
    }

    // ── Argument parsing ──────────────────────────────────────────────────

    static final class Args {
        Path db;
        Path out = Paths.get("ensemble-report");
        Set<String> prompts = new LinkedHashSet<>();
        Set<String> models = new LinkedHashSet<>();
        Set<Voter> voters = new LinkedHashSet<>();
        int folds = 5;
        long seed = 42L;
        double maxTpLoss = 0.1;
        int bootstrap = 1000;
        boolean includeMock;
        boolean list;
        boolean help;

        static Args parse(String[] argv) {
            Args a = new Args();
            for (int i = 0; i < argv.length; i++) {
                String arg = argv[i];
                String inline = null;
                int eq = arg.indexOf('=');
                if (arg.startsWith("--") && eq > 0) {
                    inline = arg.substring(eq + 1);
                    arg = arg.substring(0, eq);
                }
                switch (arg) {
                    case "--help", "-h" -> a.help = true;
                    case "--list" -> a.list = true;
                    case "--include-mock" -> a.includeMock = true;
                    case "--db" -> a.db = Paths.get(value(argv, i, inline, arg));
                    case "--out" -> a.out = Paths.get(value(argv, i, inline, arg));
                    case "--prompt", "--prompts" -> a.prompts.addAll(csv(value(argv, i, inline, arg)));
                    case "--models", "--model" -> a.models.addAll(csv(value(argv, i, inline, arg)));
                    case "--voters" -> {
                        for (String v : csv(value(argv, i, inline, arg))) a.voters.add(Voter.parse(v));
                    }
                    case "--folds" -> a.folds = intValue(value(argv, i, inline, arg), arg, 2, 100);
                    case "--seed" -> a.seed = longValue(value(argv, i, inline, arg), arg);
                    case "--bootstrap" -> a.bootstrap = intValue(value(argv, i, inline, arg), arg, 100, 100_000);
                    case "--max-tp-loss" -> {
                        String v = value(argv, i, inline, arg);
                        try {
                            a.maxTpLoss = Double.parseDouble(v);
                        } catch (NumberFormatException e) {
                            throw new IllegalArgumentException(arg + " needs a number between 0 and 1, got " + v);
                        }
                        if (!(a.maxTpLoss >= 0 && a.maxTpLoss <= 1)) {
                            throw new IllegalArgumentException(arg + " must be between 0 and 1");
                        }
                    }
                    default -> throw new IllegalArgumentException("Unknown option: " + argv[i]);
                }
                if (inline == null && takesValue(arg)) i++;
            }
            if (!a.help && a.db == null) throw new IllegalArgumentException("--db is required");
            if (a.db != null && !Files.isRegularFile(a.db)) {
                throw new IllegalArgumentException("Database file not found: " + a.db.toAbsolutePath());
            }
            return a;
        }

        Predicate<Voter> voterFilter() {
            if (!voters.isEmpty()) return voters::contains;
            return v -> (prompts.isEmpty() || prompts.contains(v.promptVersion()))
                && (models.isEmpty() || models.contains(v.model()));
        }

        private static boolean takesValue(String arg) {
            return switch (arg) {
                case "--db", "--out", "--prompt", "--prompts", "--models", "--model", "--voters", "--folds",
                     "--seed", "--bootstrap", "--max-tp-loss" -> true;
                default -> false;
            };
        }

        private static String value(String[] argv, int i, String inline, String name) {
            if (inline != null) {
                if (inline.isBlank()) throw new IllegalArgumentException(name + " needs a value");
                return inline;
            }
            if (i + 1 >= argv.length || argv[i + 1].startsWith("--")) {
                throw new IllegalArgumentException(name + " needs a value");
            }
            return argv[i + 1];
        }

        private static List<String> csv(String s) {
            List<String> out = new ArrayList<>();
            for (String p : s.split(",")) if (!p.isBlank()) out.add(p.trim());
            return out;
        }

        private static int intValue(String v, String name, int min, int max) {
            try {
                int n = Integer.parseInt(v.trim());
                if (n < min || n > max) throw new IllegalArgumentException(name + " must be " + min + ".." + max);
                return n;
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException(name + " needs a whole number, got " + v);
            }
        }

        private static long longValue(String v, String name) {
            try {
                return Long.parseLong(v.trim());
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException(name + " needs a whole number, got " + v);
            }
        }
    }
}
