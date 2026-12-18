package com.web_auto.self_test.service;

import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Consumer;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.BrowserType;
import com.microsoft.playwright.Download;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import com.web_auto.self_test.model.AgentAction;
import com.web_auto.self_test.model.DomElement;
import com.web_auto.self_test.model.RunMetrics;
import com.web_auto.self_test.model.RunMetrics.Stage;
import com.web_auto.self_test.model.RunMetrics.StepMetrics;

@Service
public class ExecutionLoopService {

    private final SnapshotEngine snapshotEngine;
    private final LocatorResolver locatorResolver;
    private final LlmClient llmClient;

    @Value("${aether.agent.max-steps:25}")
    private int maxSteps;

    @Value("${aether.agent.headless:false}")
    private boolean headless;

    /** Upper bound on planner re-invocations per run (cost guard). */
    @Value("${aether.agent.max-replans:3}")
    private int maxReplans;

    /** Failed / ineffective actions in a row before the planner is asked to replan. */
    @Value("${aether.agent.failures-before-replan:3}")
    private int failuresBeforeReplan;

    /** Ask the user before clicking payment / final booking / order buttons. */
    @Value("${aether.agent.confirm-sensitive:true}")
    private boolean confirmSensitive;

    /** How long to wait for the user to complete a login/CAPTCHA page. */
    @Value("${aether.agent.human-wait-seconds:180}")
    private int humanWaitSeconds;

    /** Grace wait after planner navigations so SPAs finish hydrating before the snapshot. */
    @Value("${aether.agent.navigation-settle-ms:800}")
    private int navigationSettleMs;

    /** -Daether.agent.dry-run=true: highlight click/fill targets and log them without acting. */
    @Value("${aether.agent.dry-run:false}")
    private boolean dryRun;

    /** -Daether.agent.auto-approve=true: skip the Safety Gate console prompt (logged). */
    @Value("${aether.agent.auto-approve:false}")
    private boolean autoApprove;

    /** Pre-flight blocks per run before a terminal click is allowed anyway (never loops). */
    @Value("${aether.agent.preflight-max-retries:2}")
    private int preflightMaxRetries = 2;

    /** How long the target highlight is shown before a click/fill fires. */
    private static final int HIGHLIGHT_MS = 300;
    // Per-attempt click budgets. Without them Playwright waits its 30s default per call, so a popup element
    // that is listed but not actionable stalled a step for ~30s before the fallbacks ran.
    static final double CLICK_TIMEOUT_MS = 3000;
    static final double FORCE_CLICK_TIMEOUT_MS = 2000;

    public ExecutionLoopService(SnapshotEngine snapshotEngine,
                                LocatorResolver locatorResolver,
                                LlmClient llmClient
) {
        this.snapshotEngine  = snapshotEngine;
        this.locatorResolver = locatorResolver;
        this.llmClient       = llmClient;
    }

    /**
     * @param act the requested action: a vision element counts as fillable only for
     *            "fill" (so a vision click still needs a real page change to be effective)
     */
    private boolean isFillable(String uid, List<DomElement> elements, String act) {
        return elements.stream()
            .filter(e -> uid != null && uid.equals(e.getUid()))
            .findFirst()
            .map(e -> {
                if (isVisionElement(e)) return "fill".equals(act);
                String tag  = e.getTag()  == null ? "" : e.getTag().toLowerCase();
                String role = e.getRole() == null ? "" : e.getRole().toLowerCase();
                String type = e.getType() == null ? "" : e.getType().toLowerCase();
                boolean textInput = tag.equals("input") && !List.of(
                    "button","submit","checkbox","radio","image","reset").contains(type);
                return textInput || tag.equals("textarea") || tag.equals("select")
                    || role.equals("textbox") || role.equals("searchbox")
                    || role.equals("combobox");
            })
            .orElse(false);
    }

    public void runAutomation(String goal) {
        RunMetrics metrics = new RunMetrics(); // end-to-end latency telemetry
        System.out.println("🚀 Starting automation for goal: " + goal);

        // Reset planner state so each run starts fresh
        llmClient.resetPlan();

        List<String> executionHistory = new ArrayList<>();

        try (Playwright playwright = Playwright.create()) {

            BrowserContext context = playwright.chromium().launchPersistentContext(
                Paths.get(System.getProperty("user.home"), ".aether-chrome-profile"),
                new BrowserType.LaunchPersistentContextOptions()
                    .setHeadless(headless)
                    .setChannel("chrome")
                    .setArgs(List.of(
                        "--disable-blink-features=AutomationControlled",
                        "--disable-infobars",
                        "--no-default-browser-check"
                    ))
            );

            applyStealthScripts(context); // context-level so new tabs get it too

            // Download handler — saves to ~/Downloads automatically
            final boolean[] downloadComplete = {false};
            Consumer<Download> onDownload = download -> {
                try {
                    var dest = Paths.get(System.getProperty("user.home"),
                        "Downloads", download.suggestedFilename());
                    download.saveAs(dest);
                    System.out.println("📥 Downloaded: " + dest.toAbsolutePath());
                    downloadComplete[0] = true;
                } catch (Exception e) {
                    System.out.println("⚠️  Download save failed: " + e.getMessage());
                }
            };

            // Follow new tabs/popups (target=_blank links, download pages):
            // the agent always works on the most recently opened tab.
            final Page[] activePage = {null};
            context.onPage(p -> {
                p.onDownload(onDownload);
                if (activePage[0] != null && activePage[0] != p)
                    System.out.println("🗂️  New tab opened — switching to it");
                activePage[0] = p;
            });

            Page page = context.newPage();
            if (activePage[0] == null) activePage[0] = page;

            // ── Bootstrap: planner picks the start URL and the initial plan ──
            // (no snapshot/embedding of about:blank)
            long plannerStart = System.nanoTime();
            String startUrl = llmClient.plan(goal, "", "", List.of(), executionHistory, null);
            metrics.recordPlanner(plannerStart, System.nanoTime());
            System.out.println("⏱️ Initial planner: " + metrics.getPlannerMs() + "ms");
            page.navigate(startUrl);
            settleAfterNavigation(page);
            executionHistory.add("navigate: " + startUrl);
            String lastResult = "Navigated to " + startUrl;

            // Recovery state
            int    consecutiveFailures = 0;
            int    replans             = 0;
            String pendingReplanReason = null;   // set by executor "replan"/"blocked" or the pre-flight gate
            int    preflightBlocks     = 0;      // terminal clicks blocked by the pre-flight check
            String lastClickedUid      = "";
            int    sameClickCount      = 0;
            String lastActionKey       = "";     // last effective action, for the repeated-fill guard

            for (int step = 1; step <= maxSteps; step++) {

                // Timing: close and print the previous step, open this one
                printStepTiming(metrics.endStep());
                StepMetrics stepMetrics = metrics.startStep(step);

                // Stop immediately if a file was downloaded
                if (downloadComplete[0]) {
                    System.out.println("🎯 Download complete — stopping after " + (step-1) + " steps.");
                    if (!llmClient.isPlanExhausted())
                        System.out.println("⚠️  The download happened before the plan finished ("
                            + llmClient.getCurrentPlanStep() + ") — the result may be incomplete.");
                    break;
                }

                // Switch to a newly opened tab; fall back if the active tab was closed
                if (activePage[0] != null && activePage[0].isClosed()) {
                    List<Page> open = context.pages();
                    activePage[0] = open.isEmpty() ? null : open.get(open.size() - 1);
                }
                if (activePage[0] == null) { System.out.println("❌ All tabs closed — stopping."); break; }
                if (activePage[0] != page) {
                    page = activePage[0];
                    try { page.waitForLoadState(); } catch (Exception ignored) {}
                    lastResult += " (a new tab opened; now working in it)";
                }

                String currentUrl = page.url();
                System.out.println("\n━━━ [STEP " + step + " | " + currentUrl + "] ━━━━━━━━━━━━━━━━━━━");
                System.out.println("📋 " + llmClient.getCurrentPlanStep());

                // Login / CAPTCHA: hand over to the human instead of automating credentials
                if (snapshotEngine.isAuthWall(page)) {
                    if (!waitForHuman(page)) {
                        System.out.println("🛑 Sign-in/verification was not completed — stopping.");
                        break;
                    }
                    executionHistory.add("user completed sign-in/verification");
                    lastResult = "The user completed sign-in/verification manually";
                    continue; // fresh snapshot of wherever the site sent us
                }

                List<DomElement> elements;
                try {
                    // Rank elements against what we are doing now, not just the overall goal
                    elements = snapshotEngine.captureInteractiveElements(page,
                        goal + " | " + llmClient.getCurrentPlanStep(), stepMetrics);
                } catch (Exception snapEx) {
                    if (downloadComplete[0]) { System.out.println("🎯 Download done — stopping."); break; }
                    System.out.println("⚠️  Snapshot failed, retrying...");
                    page.waitForTimeout(1500);
                    continue;
                }
                String pageState = snapshotEngine.capturePageState(page);

                // ── Recovery: replan when the executor is blocked or keeps failing ──
                String replanReason = replanReason(pendingReplanReason, consecutiveFailures,
                    failuresBeforeReplan, sameClickCount, lastResult);
                pendingReplanReason = null;
                if (replanReason != null) {
                    if (replans < maxReplans) {
                        replans++;
                        System.out.println("🔁 Replanning (" + replans + "/" + maxReplans + "): " + replanReason);
                        long replanStart = System.nanoTime();
                        try {
                            String url = llmClient.plan(goal, currentUrl, pageState, elements,
                                executionHistory, replanReason);
                            executionHistory.add("REPLAN: " + replanReason);
                            consecutiveFailures = 0;
                            sameClickCount = 0;
                            lastClickedUid = "";
                            if (!url.isBlank() && !url.equals(currentUrl)) {
                                page.navigate(url);
                                settleAfterNavigation(page);
                                executionHistory.add("navigate: " + url);
                                lastResult = "Replanned and navigated to " + url;
                                continue; // fresh snapshot of the new page
                            }
                            lastResult = "Replanned on the current page";
                        } catch (Exception e) {
                            System.err.println("⚠️  Replan failed: " + e.getMessage());
                        } finally {
                            recordLlmStage(metrics, stepMetrics, Stage.REPLAN, replanStart);
                        }
                    } else {
                        System.out.println("⚠️  Max replans reached — continuing with the current plan.");
                        consecutiveFailures = 0;
                        sameClickCount = 0;
                    }
                }

                // ── Executor ────────────────────────────────────────────────
                AgentAction action;
                long executorStart = System.nanoTime();
                try {
                    action = llmClient.getNextAction(goal, currentUrl, pageState, elements,
                        executionHistory, lastResult);
                    recordLlmStage(metrics, stepMetrics, Stage.EXECUTOR_LLM, executorStart);
                } catch (Exception e) {
                    recordLlmStage(metrics, stepMetrics, Stage.EXECUTOR_LLM, executorStart); // before the retry wait
                    String msg = shortMessage(e);
                    System.err.println("⚠️  Executor LLM call failed: " + msg);
                    lastResult = "LLM error: " + msg;
                    consecutiveFailures++;
                    page.waitForTimeout(1500);
                    continue;
                }

                String act    = action.getAction() == null ? "" : action.getAction().toLowerCase();
                String status = action.getStepStatus();
                System.out.println("🤖 [" + act.toUpperCase() + "] uid=" + action.getUid()
                    + " value=" + displayValue(action.getUid(), elements, action.getValue()) + " status=" + status);

                if ("complete".equals(act)) {
                    stepMetrics.markFinalVerification();
                    System.out.println("🎯 Task complete in " + step + " steps!");
                    break;
                }

                if ("replan".equals(act) || AgentAction.STATUS_BLOCKED.equals(status)) {
                    pendingReplanReason = "Executor blocked on '" + llmClient.getCurrentPlanStep() + "': "
                        + (action.getReasoning() == null ? "no reason given" : action.getReasoning());
                    executionHistory.add("BLOCKED: " + llmClient.getCurrentPlanStep());
                    continue;
                }

                if ("none".equals(act) || AgentAction.STATUS_ALREADY_DONE.equals(status)) {
                    String done = llmClient.getCurrentPlanStep();
                    llmClient.advancePlanStep();
                    executionHistory.add("verified: " + done);
                    lastResult = "Step judged already achieved: " + done;
                    consecutiveFailures = 0;
                    // New step: fresh loop guards
                    sameClickCount = 0;
                    lastClickedUid = "";
                    lastActionKey  = "";
                    System.out.println("☑️  " + lastResult);
                    continue;
                }

                // Element not in the list? The executor may name it by visible text instead.
                if (List.of("fill", "click", "select", "scroll").contains(act)
                        && (action.getUid() == null || action.getUid().isBlank())
                        && action.getTarget() != null && !action.getTarget().isBlank()) {
                    DomElement found = locatorResolver.resolveByText(page, action.getTarget());
                    if (found != null) {
                        System.out.println("🔎 Found '" + action.getTarget() + "' by text → <" + found.getTag() + ">");
                        elements = new ArrayList<>(elements);
                        elements.add(found);
                        action.setUid(found.getUid());
                    } else {
                        String msg = "REJECTED: no unique visible element with text '" + action.getTarget()
                            + "' — use an id from the list, a more exact text, or replan";
                        System.out.println("🚫 " + msg);
                        executionHistory.add(msg);
                        lastResult = msg;
                        consecutiveFailures++;
                        continue;
                    }
                }

                if (List.of("fill", "click", "select").contains(act)
                        && (action.getUid() == null || action.getUid().isBlank())) {
                    String msg = "REJECTED: " + act + " needs an element id from the Available elements list"
                        + " (the id was missing or unknown)";
                    System.out.println("🚫 " + msg);
                    executionHistory.add(msg);
                    lastResult = msg;
                    consecutiveFailures++;
                    continue;
                }

                if ("fill".equals(act) && !isFillable(action.getUid(), elements, act)) {
                    String msg = "REJECTED: '" + resolveLabel(elements, action.getUid())
                        + "' is not a text field; pick the input or click it first";
                    System.out.println("🚫 " + msg);
                    executionHistory.add(msg);
                    lastResult = msg;
                    consecutiveFailures++;
                    continue;
                }

                // Pre-flight: before a terminal click (Generate, Submit, Checkout, ...) check that the
                // page satisfies EVERY requirement of the goal; block + replan if not (capped)
                if ("click".equals(act)
                        && isTerminalAction(safetyGateLabel(findElement(action.getUid(), elements)))) {
                    String label = resolveLabel(elements, action.getUid()).replaceAll("\\s+", " ");
                    System.out.println("[PRE-FLIGHT] Checking goal before clicking '" + label + "'");
                    LlmClient.PreflightResult verdict = null;
                    long preflightStart = System.nanoTime();
                    try {
                        verdict = llmClient.verifyBeforeTerminal(goal, label, pageState,
                            selectedLabels(elements), executionHistory);
                    } catch (Exception e) {
                        System.out.println("⚠️  Pre-flight check failed (" + shortMessage(e) + ") — proceeding");
                    } finally {
                        recordLlmStage(metrics, stepMetrics, Stage.PREFLIGHT, preflightStart);
                    }
                    if (verdict != null) {
                        String missing = String.join(", ", verdict.missing());
                        switch (preflightDecision(verdict.ok(), preflightBlocks, preflightMaxRetries)) {
                            case PROCEED -> System.out.println("🛫 Pre-flight OK before '" + label + "'");
                            case BLOCK -> {
                                if (dryRun) {
                                    System.out.println("🧪 [DRY-RUN] Pre-flight would block '" + label
                                        + "' — missing/wrong: " + missing);
                                } else {
                                    preflightBlocks++;
                                    String msg = "Pre-flight blocked '" + label + "' — missing/wrong: " + missing;
                                    System.out.println("🛫 " + msg + " (" + preflightBlocks + "/"
                                        + preflightMaxRetries + ")");
                                    executionHistory.add("PRE-FLIGHT BLOCKED: " + label + " — missing: " + missing);
                                    lastResult = msg + ". Add the missing items before clicking it.";
                                    pendingReplanReason = msg + ". Plan only the steps that add/fix these, then click '"
                                        + label + "' again.";
                                    continue;
                                }
                            }
                            case PROCEED_AFTER_CAP -> System.out.println("⚠️  Pre-flight still reports missing ("
                                + missing + ") but the retry cap (" + preflightMaxRetries + ") is reached — proceeding");
                        }
                    }
                }

                // Dry run: show what the agent locked onto, without clicking/typing
                if (dryRun && ("click".equals(act) || "fill".equals(act))) {
                    DomElement dryTarget = findElement(action.getUid(), elements);
                    if (!isVisionElement(dryTarget)) {
                        try {
                            getLocator(page, action.getUid()).scrollIntoViewIfNeeded(
                                new Locator.ScrollIntoViewIfNeededOptions().setTimeout(2000));
                        } catch (Exception ignored) {}
                    }
                    highlightTarget(page, dryTarget, action.getUid());
                    String entry = "[DRY-RUN] " + act + ": " + resolveLabel(elements, action.getUid())
                        + ("fill".equals(act)
                            ? " = '" + displayValue(action.getUid(), elements, action.getValue()) + "'" : "");
                    System.out.println("🧪 " + entry + " (not performed)");
                    executionHistory.add(entry);
                    lastResult = entry + " — not performed (dry-run mode)";
                    consecutiveFailures = 0;
                    continue;
                }

                // Safety gate: irreversible actions (payment, order, booking, account deletion,
                // fund transfers) need the user's explicit OK
                if (confirmSensitive && ("click".equals(act) || "press".equals(act))
                        && isSensitiveLabel(safetyGateLabel(findElement(action.getUid(), elements)))) {
                    String label = resolveLabel(elements, action.getUid()).replaceAll("\\s+", " ");
                    if (autoApprove) {
                        System.out.println("✅ Safety Gate auto-approved (aether.agent.auto-approve): '" + label + "'");
                    } else if (!confirmSafetyGate(label)) {
                        System.out.println("🛑 Not confirmed — stopping safely before '" + label + "'.");
                        executionHistory.add("STOPPED at Safety Gate: " + label);
                        break;
                    }
                }

                // Loop guard: re-typing the same text into the same field never helps
                if (isRepeatedFill(lastActionKey, act, action.getUid(), action.getValue())) {
                    String msg = "REJECTED: you already typed '"
                        + displayValue(action.getUid(), elements, action.getValue()) + "' into '"
                        + resolveLabel(elements, action.getUid())
                        + "'. Typing only filters the list — now click the matching suggestion"
                        + " (popup elements) or press Enter";
                    System.out.println("🚫 " + msg);
                    executionHistory.add("REJECTED repeated fill: "
                        + displayValue(action.getUid(), elements, action.getValue()));
                    lastResult = msg;
                    consecutiveFailures++;
                    continue;
                }

                long actionStart = System.nanoTime();
                try {
                    String urlBefore = page.url();
                    snapshotEngine.startChangeTracking(page);
                    String verifyNote = executeAction(page, action, act, elements);
                    // Never echo a password / card field's contents back to the LLM or logs
                    if (SnapshotEngine.isSensitiveInput(findElement(action.getUid(), elements)) && !verifyNote.isBlank())
                        verifyNote = "the field does not contain the typed value (contents redacted)";
                    page.waitForTimeout(ThreadLocalRandom.current().nextInt(900, 1600));
                    boolean pageChanged = activePage[0] != page   // new tab opened
                        || downloadComplete[0]
                        || snapshotEngine.hasChangedSinceTracking(page, urlBefore);

                    // Log with human-readable label, not raw UUID
                    String label = resolveLabel(elements, action.getUid());
                    String historyEntry = act + ": " + (
                        act.equals("navigate") ? action.getValue() :
                        act.equals("fill")     ? label + " = '"
                                                 + displayValue(action.getUid(), elements, action.getValue()) + "'" :
                        act.equals("select")   ? label + " = '" + action.getValue() + "'" :
                        act.equals("press")    ? action.getValue() :
                        act.equals("scroll")   ? (label.isBlank() ? action.getValue() : "to " + label) :
                        label
                    );

                    boolean effective = isEffective(act, pageChanged, verifyNote,
                        isFillable(action.getUid(), elements, act));
                    if (effective) {
                        consecutiveFailures = 0;
                        executionHistory.add(historyEntry);
                        lastResult = "OK: " + historyEntry
                            + (pageChanged ? " (page changed)" : " (no visible page change)");
                        System.out.println("✅ " + historyEntry);
                        lastActionKey = actionKey(act, action.getUid(), action.getValue());

                        // After typing: tell the executor what the field's suggestion list shows
                        // (not for vision fills: Enter was already pressed)
                        if ("fill".equals(act) && !isSearchInput(action.getUid(), elements)
                                && !isVisionElement(findElement(action.getUid(), elements))) {
                            List<String> suggestions = snapshotEngine.visibleSuggestions(page);
                            lastResult += suggestionHint(suggestions);
                            if (!suggestions.isEmpty())
                                System.out.println("💡 Suggestions: " + suggestions);
                        }
                        // Advance when the executor said this action finishes the step, or when an
                        // auto-submitting fill / a click navigated (the step is evidently done even
                        // if the executor said "in_progress" — prevents plan-step drift)
                        DomElement target = findElement(action.getUid(), elements);
                        boolean autoSubmitFill = "fill".equals(act)
                            && (isSearchInput(action.getUid(), elements) || isVisionElement(target));
                        boolean navigated = activePage[0] != page || !page.url().equals(urlBefore);
                        if (shouldAdvanceStep(act, status, autoSubmitFill, navigated)) {
                            if (!AgentAction.STATUS_FINAL.equals(status))
                                System.out.println("⏭️  Page navigated after " + act
                                    + " — advancing the plan (executor said " + status + ")");
                            llmClient.advancePlanStep();
                            lastActionKey = ""; // new step: fresh repeated-fill guard
                        }
                    } else {
                        consecutiveFailures++;
                        String why = verifyNote.isBlank() ? "no visible page change" : verifyNote;
                        executionHistory.add("INEFFECTIVE: " + historyEntry + " — " + why);
                        lastResult = "INEFFECTIVE: " + historyEntry + " — " + why;
                        System.out.println("⚠️  " + lastResult);
                    }

                    // Track repeated ineffective clicks on the same element; any effective
                    // action (and so any plan advance) resets the guard
                    sameClickCount = sameClickCountAfter(act, action.getUid(), effective,
                        lastClickedUid, sameClickCount);
                    if (effective) lastClickedUid = "";
                    else if ("click".equals(act) && action.getUid() != null) lastClickedUid = action.getUid();

                } catch (Exception e) {
                    String msg = shortMessage(e);
                    System.err.println("⚠️  Action failed: " + msg);
                    executionHistory.add("FAILED: " + act + " — " + msg);
                    lastResult = "FAILED: " + act + " — " + msg;
                    consecutiveFailures++;
                } finally {
                    stepMetrics.addSince(Stage.ACTION, actionStart);
                }
            }

            printStepTiming(metrics.endStep()); // last step, before browser shutdown
            context.close();

        } catch (Exception e) {
            System.err.println("❌ Loop failed: " + e.getMessage());
            e.printStackTrace();
        } finally {
            printStepTiming(metrics.endStep()); // step left open by an exception
            metrics.finish();
            System.out.println(metrics.formatSummary());
        }
    }

    /** Universal SPA hydration grace wait after a planner-driven navigation. */
    private void settleAfterNavigation(Page page) {
        if (navigationSettleMs > 0) page.waitForTimeout(navigationSettleMs);
    }

    // ── Latency telemetry ────────────────────────────────────────────────────

    private static void printStepTiming(StepMetrics finished) {
        if (finished != null) System.out.println(finished.formatLine());
    }

    /** Records an LLM call into the step's stage and the run's first-to-last LLM span. */
    private static void recordLlmStage(RunMetrics metrics, StepMetrics step, Stage stage, long startNanos) {
        long end = System.nanoTime();
        step.add(stage, end - startNanos);
        metrics.recordLlmCall(startNanos, end);
    }

    // ── Verification / recovery decisions (pure, unit-tested) ───────────────

    /**
     * Deterministic verification of an executed action.
     * fill: the field must contain the typed value (verifyNote empty).
     * click: must produce an observable page change.
     * navigate / press: succeeded if they did not throw.
     */
    static boolean isEffective(String act, boolean pageChanged, String verifyNote, boolean targetIsField) {
        if (verifyNote != null && !verifyNote.isBlank()) return false;
        return switch (act) {
            // clicking a text field just focuses it — often no DOM change, still fine
            case "click" -> pageChanged || targetIsField;
            default -> true;
        };
    }

    /**
     * Whether an EFFECTIVE action completes the current plan step.
     * "final" always does (except scroll, which only prepares the real action).
     * A click or an auto-submitting fill (search input / vision fill + Enter) that
     * navigated also does, even when the executor said "in_progress".
     */
    static boolean shouldAdvanceStep(String act, String status, boolean autoSubmitFill, boolean navigated) {
        if ("scroll".equals(act)) return false;
        if (AgentAction.STATUS_FINAL.equals(status)) return true;
        return navigated && ("click".equals(act) || autoSubmitFill);
    }

    private static final java.util.regex.Pattern SENSITIVE = java.util.regex.Pattern.compile(
        "(?i)\\b(pay|pay now|make payment|proceed to pay(ment)?|place (your )?order|buy now|purchase|"
        + "complete (purchase|booking|order)|confirm (and pay|booking|purchase|order|payment)|book now|"
        + "continue to payment|checkout|submit payment|"
        + "delete (my |your |the )?account|permanently delete|transfer (the )?funds)\\b");

    /** True for buttons/links whose action is irreversible: spending money, booking/ordering, deleting, transferring. */
    static boolean isSensitiveLabel(String label) {
        return label != null && SENSITIVE.matcher(label.replaceAll("\\s+", " ")).find();
    }

    private static final List<String> TERMINAL_KEYWORDS = List.of(
        "generate", "submit", "checkout", "place order", "confirm booking", "book now", "search flights", "download");

    /**
     * True for buttons that commit the whole task (Generate, Submit, Checkout, Download, ...).
     * Plain case-insensitive substring match: button text is often glued to a shortcut hint
     * ("GENERATECTRL + ⏎") or written in camel case ("SubmitOrder"), which word boundaries miss.
     * A false positive only costs one fail-open, capped verification call.
     */
    static boolean isTerminalAction(String label) {
        if (label == null) return false;
        String l = label.replaceAll("\\s+", " ").toLowerCase(java.util.Locale.ROOT);
        return TERMINAL_KEYWORDS.stream().anyMatch(l::contains);
    }

    enum PreflightDecision { PROCEED, BLOCK, PROCEED_AFTER_CAP }

    /** ok → proceed; not ok → block (and replan) until {@code maxRetries} blocks, then proceed. */
    static PreflightDecision preflightDecision(boolean ok, int blocksSoFar, int maxRetries) {
        if (ok) return PreflightDecision.PROCEED;
        return blocksSoFar < maxRetries ? PreflightDecision.BLOCK : PreflightDecision.PROCEED_AFTER_CAP;
    }

    /** Labels of currently selected/checked elements, for the pre-flight check. */
    private static List<String> selectedLabels(List<DomElement> elements) {
        List<String> out = new ArrayList<>();
        for (DomElement e : elements) {
            if (!e.isSelected()) continue;
            String l = safetyGateLabel(e);
            if (!l.isBlank()) out.add(l);
        }
        return out;
    }

    /** Everything the Safety Gate inspects on the target: visible text, aria-label and placeholder. */
    static String safetyGateLabel(DomElement e) {
        if (e == null) return "";
        List<String> parts = new ArrayList<>();
        for (String s : new String[] { e.getText(), e.getAriaLabel(), e.getPlaceholder() })
            if (s != null && !s.isBlank()) parts.add(s);
        return String.join(" | ", parts);
    }

    /** Value as it may appear in logs / history / LLM context: "[REDACTED]" for password and card fields. */
    private static String displayValue(String uid, List<DomElement> elements, String value) {
        return SnapshotEngine.isSensitiveInput(findElement(uid, elements)) ? SnapshotEngine.REDACTED : value;
    }

    /** Safety Gate console prompt; anything but "y"/"yes" (incl. headless / no console input) means no. */
    private boolean confirmSafetyGate(String label) {
        if (headless) {
            System.out.println("⚠️ Safety Gate: '" + label + "' needs confirmation, but the run is headless.");
            return false;
        }
        System.out.print("\n⚠️ Safety Gate: Confirm action on '" + label + "'? [y/N]: ");
        System.out.flush();
        try {
            String answer = new java.io.BufferedReader(new java.io.InputStreamReader(System.in)).readLine();
            return answer != null && List.of("yes", "y").contains(answer.trim().toLowerCase());
        } catch (Exception e) {
            return false;
        }
    }

    static String actionKey(String act, String uid, String value) {
        return act + "|" + uid + "|" + (value == null ? "" : value.trim().toLowerCase());
    }

    /** True if this fill repeats the last effective action exactly (same field, same text). */
    static boolean isRepeatedFill(String lastActionKey, String act, String uid, String value) {
        return "fill".equals(act) && actionKey(act, uid, value).equals(lastActionKey);
    }

    /** Text appended to the last-action result after typing into a non-search field. */
    static String suggestionHint(List<String> suggestions) {
        if (suggestions == null || suggestions.isEmpty())
            return ". No suggestion list appeared.";
        return ". Suggestions shown: " + String.join(" | ", suggestions)
            + " → typing did not choose anything yet: click the matching suggestion or press Enter.";
    }

    /**
     * Same-element click counter after an executed action. An effective action resets
     * it to 0 (so a successful 3rd attempt never causes a false replan on the next
     * step); an ineffective click on the same element as last time increments it.
     */
    static int sameClickCountAfter(String act, String uid, boolean effective,
                                   String lastClickedUid, int sameClickCount) {
        if (effective) return 0;
        if (!"click".equals(act) || uid == null) return sameClickCount;
        return uid.equals(lastClickedUid) ? sameClickCount + 1 : 0;
    }

    /** Returns why a replan is needed, or null if execution should continue. */
    static String replanReason(String pendingReason, int consecutiveFailures, int failureThreshold,
                               int sameClickCount, String lastResult) {
        if (pendingReason != null) return pendingReason;
        if (consecutiveFailures >= failureThreshold)
            return consecutiveFailures + " consecutive failed or ineffective actions. Last result: " + lastResult;
        if (sameClickCount >= 2)
            return "The same element was clicked 3 times in a row without completing the step. Last result: " + lastResult;
        return null;
    }

    private static String shortMessage(Exception e) {
        String msg = e.getMessage() == null ? e.getClass().getSimpleName()
            : e.getMessage().replaceAll("\\s+", " ");
        return msg.length() > 220 ? msg.substring(0, 220) + "..." : msg;
    }

    // ── Action execution ─────────────────────────────────────────────────────

    /** Executes the action; returns a verification problem description, or "" if none. */
    private String executeAction(Page page, AgentAction action, String act,
                                 List<DomElement> elements) {
        DomElement target = findElement(action.getUid(), elements);
        if (isVisionElement(target) && !"navigate".equals(act))
            return executeVisionAction(page, action, act, target);

        switch (act) {

            case "navigate" -> {
                System.out.println("🌐 Navigating to: " + action.getValue());
                page.navigate(action.getValue());
            }

            case "click" -> {
                Locator locator = getLocator(page, action.getUid());
                try { // bring it on screen first so the highlight is visible
                    locator.scrollIntoViewIfNeeded(
                        new Locator.ScrollIntoViewIfNeededOptions().setTimeout(CLICK_TIMEOUT_MS));
                } catch (Exception ignored) {} // safeClick has its own fallbacks
                highlightTarget(page, target, action.getUid());
                safeClick(page, locator, action.getUid());
            }

            case "select" -> {
                return selectOption(getLocator(page, action.getUid()), action.getValue());
            }

            case "scroll" -> {
                if (action.getUid() != null && !action.getUid().isBlank()) {
                    getLocator(page, action.getUid()).scrollIntoViewIfNeeded();
                } else {
                    boolean up = action.getValue() != null && action.getValue().toLowerCase().contains("up");
                    Object moved = page.evaluate("""
                        dy => { const before = window.scrollY;
                                window.scrollBy(0, dy * window.innerHeight * 0.8);
                                return Math.abs(window.scrollY - before) > 2; }
                        """, up ? -1 : 1);
                    page.waitForTimeout(400);
                    if (!Boolean.TRUE.equals(moved))
                        return "the page did not move (already at the " + (up ? "top" : "bottom")
                            + "). Scrolling will not reveal it — use \"target\" with the element's text, or replan";
                }
                page.waitForTimeout(400);
            }

            case "fill" -> {
                Locator locator = getLocator(page, action.getUid());
                if (isTag(action.getUid(), elements, "select")) // native dropdown: choose, don't type
                    return selectOption(locator, action.getValue());
                locator.scrollIntoViewIfNeeded();
                highlightTarget(page, target, action.getUid());
                // Click to focus, clear existing text, then type fresh
                // This fixes the search box retaining "Spring Web" when filling "Lombok"
                // React controlled inputs need selectAll then type — fill("") alone doesn't work
                try {
                    locator.click();
                    page.waitForTimeout(200);
                    locator.press("Control+a"); // select all existing text
                    page.waitForTimeout(100);
                    locator.press("Delete");     // delete selection
                    page.waitForTimeout(100);
                } catch (Exception ignored) {}
                typeHumanLike(locator, action.getValue());
                // Verify before Enter — submitting may navigate away from the field
                String note = verifyFilled(locator, action.getValue());
                // Auto-press Enter only for search inputs
                if (isSearchInput(action.getUid(), elements)) {
                    page.waitForTimeout(200);
                    locator.press("Enter");
                    System.out.println("↵  Enter pressed (search input)");
                }
                return note;
            }

            case "press" -> {
                String key = action.getValue() != null && !action.getValue().isBlank() ? action.getValue() : "Enter";
                if (action.getUid() != null && !action.getUid().isBlank()) {
                    getLocator(page, action.getUid()).press(key);
                } else {
                    page.keyboard().press(key);
                }
            }

            default -> throw new IllegalArgumentException("Unknown action '" + act + "'");
        }
        return "";
    }

    /**
     * Coordinate-based execution for Mirage (vision-detected) elements: they have no
     * DOM node, so LocatorResolver cannot target them. Returns a verification problem or "".
     */
    private String executeVisionAction(Page page, AgentAction action, String act, DomElement el) {
        if (el.getCenterX() == null || el.getCenterY() == null)
            return "vision element has no coordinates";
        if ("select".equals(act))
            return "select needs a native <select> from the DOM list, not a vision element";

        // Detections from a short-page sweep may sit in another viewport: scroll there first,
        // then use where the target is on screen NOW for both the highlight and the mouse
        double[] pt = visionViewportPoint(page, el);
        double x = pt[0], y = pt[1];
        System.out.println("👁️  Vision " + act + " at (" + Math.round(x) + ", " + Math.round(y) + ")");
        if ("click".equals(act) || "fill".equals(act)) highlightPoint(page, x, y);

        switch (act) {
            case "click" -> page.mouse().click(x, y);

            case "fill" -> {
                String value = action.getValue() == null ? "" : action.getValue();
                page.mouse().click(x, y);
                page.waitForTimeout(200);
                page.keyboard().press("Control+a");
                page.waitForTimeout(100);
                page.keyboard().press("Delete");
                page.waitForTimeout(100);
                page.keyboard().type(value, new com.microsoft.playwright.Keyboard.TypeOptions()
                    .setDelay(ThreadLocalRandom.current().nextInt(40, 110)));
                String note = verifyFocusedField(page, value); // before Enter, which may navigate
                page.waitForTimeout(200);
                page.keyboard().press("Enter");
                System.out.println("↵  Enter pressed (vision fill)");
                return note;
            }

            case "press" -> {
                String key = action.getValue() != null && !action.getValue().isBlank() ? action.getValue() : "Enter";
                page.mouse().click(x, y);
                page.keyboard().press(key);
            }

            // visionViewportPoint above already scrolled the detection into view
            case "scroll" -> page.waitForTimeout(200);

            default -> throw new IllegalArgumentException("Unknown action '" + act + "'");
        }
        return "";
    }

    // ── Target highlight (visible in screen recordings) ──────────────────────

    /**
     * Draws a red outline (3px solid #FF3B30, offset 2px) over the target and waits
     * {@link #HIGHLIGHT_MS} ms so recordings show what the agent locked onto right
     * before acting. The outline is a click-through overlay box (pointer-events:none),
     * not a style change on the element: SnapshotEngine's change tracker ignores it,
     * so the highlight can never make an action look effective. It removes itself
     * shortly after the action fires. Never throws.
     */
    private void highlightTarget(Page page, DomElement el, String uid) {
        if (isVisionElement(el)) {
            if (el.getCenterX() == null || el.getCenterY() == null) return;
            double[] pt = visionViewportPoint(page, el); // scrolls a swept detection into view
            highlightPoint(page, pt[0], pt[1]);
            return;
        }
        if (uid == null || uid.isBlank()) return;
        Map<String, Object> arg = new HashMap<>();
        arg.put("uid", uid);
        drawHighlight(page, arg);
    }

    /** Highlight box centered on a viewport point (vision targets). */
    private void highlightPoint(Page page, double x, double y) {
        Map<String, Object> arg = new HashMap<>();
        arg.put("x", x - 20);
        arg.put("y", y - 14);
        arg.put("w", 40);
        arg.put("h", 28);
        drawHighlight(page, arg);
    }

    /**
     * Viewport point of a vision detection right now. Its page-space Y is its capture
     * viewport Y plus the capture scroll offset; if that is outside the current view,
     * the window is scrolled to center it first. Falls back to the stored center.
     */
    private double[] visionViewportPoint(Page page, DomElement el) {
        double fallbackY = el.getCenterY();
        try {
            Object y = page.evaluate("""
                py => {
                    const vh = window.innerHeight;
                    let y = py - window.scrollY;
                    if (y < 0 || y >= vh) {
                        window.scrollTo({ top: Math.max(0, py - vh / 2), left: window.scrollX, behavior: 'instant' });
                        y = py - window.scrollY;
                    }
                    return y;
                }
                """, SnapshotEngine.pageY(el));
            return new double[] { el.getCenterX(), y instanceof Number n ? n.doubleValue() : fallbackY };
        } catch (Exception e) {
            return new double[] { el.getCenterX(), fallbackY };
        }
    }

    private void drawHighlight(Page page, Map<String, Object> arg) {
        try {
            Object shown = page.evaluate("""
                a => {
                    let r = a;
                    if (a.uid) {
                        const el = document.querySelector('[data-aether-id="' + a.uid + '"]');
                        if (!el) return false;
                        const b = el.getBoundingClientRect();
                        if (!b.width || !b.height) return false;
                        r = { x: b.left, y: b.top, w: b.width, h: b.height };
                    }
                    const old = document.getElementById('__aether_hl');
                    if (old) old.remove();
                    const box = document.createElement('div');
                    box.id = '__aether_hl';
                    Object.assign(box.style, {
                        position: 'fixed', left: r.x + 'px', top: r.y + 'px',
                        width: r.w + 'px', height: r.h + 'px', boxSizing: 'border-box',
                        outline: '3px solid #FF3B30', outlineOffset: '2px',
                        pointerEvents: 'none', zIndex: '2147483647', background: 'transparent'
                    });
                    (document.body || document.documentElement).appendChild(box);
                    setTimeout(() => box.remove(), 800); // still visible when the click/fill fires
                    return true;
                }
                """, arg);
            if (Boolean.TRUE.equals(shown)) page.waitForTimeout(HIGHLIGHT_MS);
        } catch (Exception ignored) {
            // highlighting is cosmetic: never block the action
        }
    }

    /** Reads the focused field back after a coordinate fill; "" if it matches or can't be read. */
    private String verifyFocusedField(Page page, String expected) {
        if (expected == null || expected.isBlank()) return "";
        try {
            Object actual = page.evaluate("""
                () => { const a = document.activeElement;
                        if (!a || a === document.body) return null;
                        if ('value' in a && typeof a.value === 'string') return a.value;
                        return a.isContentEditable ? a.innerText : null; }
                """);
            if (actual == null) return ""; // focus is not a text field we can read — don't penalise
            return fieldMatches(actual.toString(), expected) ? ""
                : "field shows '" + actual + "' instead of '" + expected + "'";
        } catch (Exception e) {
            return "";
        }
    }

    /** Selects an option of a native &lt;select&gt; by value or visible label; returns "" on success. */
    private String selectOption(Locator locator, String value) {
        if (value == null || value.isBlank()) return "select needs the option text in \"value\"";
        locator.scrollIntoViewIfNeeded();
        List<String> chosen;
        try {
            chosen = locator.selectOption(value);                       // matches value or label
        } catch (Exception e) {
            chosen = locator.selectOption(new com.microsoft.playwright.options.SelectOption().setLabel(value));
        }
        return chosen.isEmpty() ? "no option matching '" + value + "'" : "";
    }

    private boolean isTag(String uid, List<DomElement> elements, String tag) {
        return elements.stream()
            .anyMatch(e -> uid != null && uid.equals(e.getUid()) && tag.equalsIgnoreCase(e.getTag()));
    }

    /** Reads the field back; returns "" if it contains the expected text. */
    private String verifyFilled(Locator locator, String expected) {
        if (expected == null || expected.isBlank()) return "";
        String actual;
        try {
            actual = locator.inputValue(new Locator.InputValueOptions().setTimeout(2000));
        } catch (Exception e) {
            try {
                actual = locator.innerText(new Locator.InnerTextOptions().setTimeout(2000)); // contenteditable
            } catch (Exception e2) {
                return ""; // cannot read back — don't penalise
            }
        }
        return fieldMatches(actual, expected) ? ""
            : "field shows '" + actual + "' instead of '" + expected + "'";
    }

    static boolean fieldMatches(String actual, String expected) {
        if (actual == null) return false;
        String a = actual.replaceAll("\\s+", " ").trim().toLowerCase();
        String e = expected.replaceAll("\\s+", " ").trim().toLowerCase();
        return a.contains(e); // allows autocomplete reformatting, e.g. "Delhi" → "Delhi (DEL)"
    }

    // ── Click with 3 fallbacks ───────────────────────────────────────────────

    private void safeClick(Page page, Locator locator, String uid) {
        // Try 1: scroll → wait → hover → click (bounded; skipped when the element is not visible right now,
        // since waiting for actionability on a hidden popup item only burns the timeout)
        boolean visible;
        try { visible = locator.isVisible(); } catch (Exception e) { visible = false; }
        if (visible) {
            try {
                locator.scrollIntoViewIfNeeded(
                    new Locator.ScrollIntoViewIfNeededOptions().setTimeout(CLICK_TIMEOUT_MS));
                page.waitForTimeout(ThreadLocalRandom.current().nextInt(80, 200));
                locator.hover(new Locator.HoverOptions().setTimeout(CLICK_TIMEOUT_MS));
                page.waitForTimeout(ThreadLocalRandom.current().nextInt(80, 250));
                locator.click(new Locator.ClickOptions().setTimeout(CLICK_TIMEOUT_MS));
                return;
            } catch (Exception e) {
                System.out.println("⚠️  Normal click failed: " + e.getMessage().split("\n")[0]);
            }
        } else {
            System.out.println("⚠️  " + uid + " not visible — skipping normal click");
        }

        // Try 2: force click (skips viewport/stability checks)
        try {
            System.out.println("🔄 Force click...");
            locator.click(new Locator.ClickOptions().setForce(true).setTimeout(FORCE_CLICK_TIMEOUT_MS));
            return;
        } catch (Exception e) {
            System.out.println("⚠️  Force click failed: " + e.getMessage().split("\n")[0]);
        }

        // Try 3: JS MouseEvent dispatch (works even for CSS-pinned off-screen elements)
        try {
            System.out.println("🔄 JS dispatch click...");
            page.evaluate("""
                (selector) => {
                    const el = document.querySelector(selector);
                    if (!el) return;
                    const rect = el.getBoundingClientRect();
                    const cx = rect.left + rect.width  / 2;
                    const cy = rect.top  + rect.height / 2;
                    ['mousedown','mouseup','click'].forEach(type =>
                        el.dispatchEvent(new MouseEvent(type, {
                            bubbles: true, cancelable: true, clientX: cx, clientY: cy
                        }))
                    );
                }
                """, "[data-aether-id='" + uid + "']");
        } catch (Exception e) {
            System.out.println("❌ All click methods failed for: " + uid);
            throw new RuntimeException("Click failed for: " + uid);
        }
    }

    // ── Helpers ──────────────────────────────────────────────────────────────

    private Locator getLocator(Page page, String uid) {
        if (uid == null || uid.isBlank())
            throw new IllegalArgumentException("UID is blank");
        return locatorResolver.resolve(page, uid);
    }

    private static DomElement findElement(String uid, List<DomElement> elements) {
        if (uid == null || uid.isBlank()) return null;
        return elements.stream().filter(e -> uid.equals(e.getUid())).findFirst().orElse(null);
    }

    /** True for Mirage (screenshot-detected) elements, which are acted on by coordinates. */
    static boolean isVisionElement(DomElement e) {
        return e != null && ((e.getUid() != null && e.getUid().startsWith("vision-"))
            || "mirage".equals(e.getSource()));
    }

    private boolean isSearchInput(String uid, List<DomElement> elements) {
        return elements.stream()
            .filter(e -> uid != null && uid.equals(e.getUid()))
            .findFirst()
            .map(e -> {
                String role = e.getRole()        != null ? e.getRole().toLowerCase()        : "";
                String type = e.getType()        != null ? e.getType().toLowerCase()        : "";
                String ph   = e.getPlaceholder() != null ? e.getPlaceholder().toLowerCase() : "";
                String tag  = e.getTag()         != null ? e.getTag().toLowerCase()         : "";
                return role.contains("search") || role.contains("combobox") ||
                       type.equals("search")   || ph.contains("search") ||
                       (tag.equals("input")    && ph.contains("search"));
            })
            .orElse(false);
    }

    private String resolveLabel(List<DomElement> elements, String uid) {
        if (uid == null || uid.isBlank()) return "";
        return elements.stream()
            .filter(e -> uid.equals(e.getUid()))
            .findFirst()
            .map(e -> {
                if (e.getText()        != null && !e.getText().isBlank())        return e.getText();
                if (e.getAriaLabel()   != null && !e.getAriaLabel().isBlank())   return e.getAriaLabel();
                if (e.getPlaceholder() != null && !e.getPlaceholder().isBlank()) return e.getPlaceholder();
                return uid;
            })
            .orElse(uid);
    }

    private void typeHumanLike(Locator locator, String value) {
        locator.click();
        locator.fill("");
        int delay = ThreadLocalRandom.current().nextInt(40, 110);
        locator.pressSequentially(value, new Locator.PressSequentiallyOptions().setDelay(delay));
    }


    /**
     * Waits (headed mode only) for the user to finish a login/CAPTCHA in the
     * browser window. The agent never types credentials. Returns true once the
     * page is no longer an auth wall.
     */
    private boolean waitForHuman(Page page) {
        if (headless) return false;
        System.out.println("🔐 Sign-in or verification required at " + page.url());
        System.out.println("   Please complete it in the browser window. Waiting up to "
            + humanWaitSeconds + "s... (the session is saved in the agent's Chrome profile)");
        long deadline = System.currentTimeMillis() + humanWaitSeconds * 1000L;
        while (System.currentTimeMillis() < deadline) {
            page.waitForTimeout(2000);
            if (page.isClosed() || !snapshotEngine.isAuthWall(page)) {
                System.out.println("✅ Continuing after sign-in/verification.");
                return true;
            }
        }
        return false;
    }

    private void applyStealthScripts(BrowserContext context) {
        context.addInitScript("""
            Object.defineProperty(navigator, 'webdriver', { get: () => undefined });
            Object.defineProperty(navigator, 'plugins',   { get: () => [1,2,3,4,5] });
            Object.defineProperty(navigator, 'languages', { get: () => ['en-US','en'] });
            window.chrome = window.chrome || { runtime: {} };
        """);
    }
}
