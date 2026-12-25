package com.web_auto.self_test.service;

import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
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

    /** On-screen agent HUD + cursor overlay (cosmetic; -Daether.agent.hud=false turns it off). */
    @Value("${aether.agent.hud:true}")
    private boolean hudEnabled = true;

    /** Pre-flight blocks per run before a terminal click is allowed anyway (never loops). */
    @Value("${aether.agent.preflight-max-retries:2}")
    private int preflightMaxRetries = 2;

    /** How long the target highlight is shown before a click/fill fires. */
    private static final int HIGHLIGHT_MS = 300;
    // Per-attempt click budgets. Without them Playwright waits its 30s default per call, so a popup element
    // that is listed but not actionable stalled a step for ~30s before the fallbacks ran.
    static final double CLICK_TIMEOUT_MS = 3000;
    static final double FORCE_CLICK_TIMEOUT_MS = 2000;
    /** Pause after starting a cursor glide so recordings show it reach the target (HUD on only). */
    private static final int CURSOR_GLIDE_MS = 380;
    // Last cursor position, carried across navigations so the cursor resumes where it was
    private double cursorX = -1, cursorY = -1;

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
        cursorX = -1;
        cursorY = -1;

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
            hudStatus(page, "Planning…");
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
            Set<String> toggledItems   = new HashSet<>(); // pageKey|title of popup/toggle items clicked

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
                hudStatus(page, "Reading page…"); // also re-injects the overlay after a navigation

                // Login / CAPTCHA: hand over to the human instead of automating credentials
                if (snapshotEngine.isAuthWall(page)) {
                    hudStatus(page, "Waiting for you to sign in…");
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
                        hudStatus(page, "Replanning…");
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
                hudStatus(page, "Thinking…");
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
                    hudStatus(page, "Goal complete ✓");
                    System.out.println("🎯 Task complete in " + step + " steps!");
                    break;
                }

                if ("replan".equals(act) || AgentAction.STATUS_BLOCKED.equals(status)) {
                    pendingReplanReason = "Executor blocked on '" + llmClient.getCurrentPlanStep() + "': "
                        + (action.getReasoning() == null ? "no reason given" : action.getReasoning());
                    executionHistory.add("BLOCKED: " + llmClient.getCurrentPlanStep());
                    hudStatus(page, "Blocked — replanning…");
                    continue;
                }

                if ("none".equals(act) || AgentAction.STATUS_ALREADY_DONE.equals(status)) {
                    String done = llmClient.getCurrentPlanStep();
                    hudStatus(page, "Already done ✓");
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

                // Double-toggle guard: clicking an already-added popup/toggle item again would remove it.
                // Deterministic: earlier effective click on the same page + still selected/listed now.
                DomElement clickTarget = "click".equals(act) ? findElement(action.getUid(), elements) : null;
                String toggleTitle = isToggleLike(clickTarget) ? snapshotEngine.itemTitle(page, action.getUid()) : "";
                if (!toggleTitle.isBlank() && isDoubleToggle(toggledItems, pageKey(page.url()), toggleTitle,
                        clickTarget.isSelected(), clickTarget.isInPopup(),
                        clickTarget.isInPopup() && snapshotEngine.isShownOutsidePopups(page, toggleTitle))) {
                    String done = llmClient.getCurrentPlanStep();
                    System.out.println("🛑 Prevented double-toggle on '" + toggleTitle + "' (already selected)");
                    hudStatus(page, "Already added ✓ " + toggleTitle);
                    llmClient.advancePlanStep();
                    executionHistory.add("verified: " + done + " ('" + toggleTitle
                        + "' already selected — second click prevented)");
                    lastResult = "Step judged already achieved: '" + toggleTitle + "' is already selected;"
                        + " clicking it again would remove it";
                    consecutiveFailures = 0;
                    sameClickCount = 0;
                    lastClickedUid = "";
                    lastActionKey  = "";
                    continue;
                }

                // Pre-flight: before a terminal click (Generate, Submit, Checkout, ...) check that the
                // page satisfies EVERY requirement of the goal; block + replan if not (capped)
                DomElement terminalTarget = "click".equals(act) ? findElement(action.getUid(), elements) : null;
                if (terminalTarget != null && isTerminalAction(safetyGateLabel(terminalTarget))
                        && opensPopupInstead(terminalTarget, page.url())) {
                    System.out.println("[PRE-FLIGHT] Skipped '" + resolveLabel(elements, action.getUid())
                        .replaceAll("\\s+", " ") + "' (opens popup/modal)");
                } else if (terminalTarget != null && isTerminalAction(safetyGateLabel(terminalTarget))) {
                    String label = resolveLabel(elements, action.getUid()).replaceAll("\\s+", " ");
                    System.out.println("[PRE-FLIGHT] Checking goal before clicking '" + label + "'");
                    hudStatus(page, "Pre-flight checking…");
                    LlmClient.PreflightResult verdict = null;
                    long preflightStart = System.nanoTime();
                    // Live evidence only (no action history): read straight from the DOM right now
                    List<String> liveFields     = snapshotEngine.liveFieldValues(page);
                    List<String> liveSelections = snapshotEngine.liveSelections(page);
                    List<String> confirmedItems = new ArrayList<>();
                    for (String title : toggledTitles(toggledItems, pageKey(page.url())))
                        if (snapshotEngine.isShownOutsidePopups(page, title)) confirmedItems.add(title);
                    try {
                        verdict = llmClient.verifyBeforeTerminal(goal, label,
                            snapshotEngine.capturePageState(page, PREFLIGHT_TEXT_LIMIT), selectedLabels(elements),
                            liveFields, liveSelections, confirmedItems);
                    } catch (Exception e) {
                        System.out.println("⚠️  Pre-flight check failed (" + shortMessage(e) + ") — proceeding");
                    } finally {
                        recordLlmStage(metrics, stepMetrics, Stage.PREFLIGHT, preflightStart);
                    }
                    if (verdict != null && !verdict.ok()) {
                        // Deterministic cross-check: drop "missing" items the live DOM shows as satisfied
                        // and items about settings the goal never states (site defaults)
                        List<String> evidence = new ArrayList<>(liveSelections);
                        evidence.addAll(liveFields);
                        evidence.addAll(confirmedItems);
                        List<String> still = unresolvedPreflightMissing(goal, verdict.missing(), evidence);
                        if (still.size() < verdict.missing().size()) {
                            List<String> dropped = new ArrayList<>(verdict.missing());
                            dropped.removeAll(still);
                            System.out.println("[PRE-FLIGHT] Dropped false positives (live DOM shows them satisfied"
                                + " or the goal does not request them): " + dropped);
                        }
                        verdict = still.isEmpty()
                            ? new LlmClient.PreflightResult(true, List.of(), "all reported items verified on the live page")
                            : new LlmClient.PreflightResult(false, still, verdict.reason());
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
                                    hudStatus(page, "Pre-flight blocked — missing: " + missing);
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
                    hudStatus(page, "[Dry run] " + hudActionText(act, resolveLabel(elements, action.getUid()),
                        displayValue(action.getUid(), elements, action.getValue()), llmClient.getCurrentPlanStep()));
                    highlightTarget(page, dryTarget, action.getUid(), "click".equals(act) ? "hand" : "arrow");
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
                    } else if (!confirmSafetyGate(page, label)) {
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
                    hudStatus(page, hudActionText(act, resolveLabel(elements, action.getUid()),
                        displayValue(action.getUid(), elements, action.getValue()), llmClient.getCurrentPlanStep()));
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
                        if (!toggleTitle.isBlank()) toggledItems.add(toggleKey(pageKey(urlBefore), toggleTitle));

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

    // ── Double-toggle guard ──────────────────────────────────────────────────

    private static final List<String> TOGGLE_ROLES = List.of("checkbox", "switch", "option", "menuitemcheckbox");

    /** Items whose second click undoes the first: popup rows (dependency pickers), checkboxes, switches. */
    static boolean isToggleLike(DomElement e) {
        if (e == null || isVisionElement(e)) return false;
        String role = e.getRole() == null ? "" : e.getRole().toLowerCase(java.util.Locale.ROOT);
        String type = e.getType() == null ? "" : e.getType().toLowerCase(java.util.Locale.ROOT);
        return e.isInPopup() || TOGGLE_ROLES.contains(role) || "checkbox".equals(type);
    }

    /** Page identity for the guard: URL without query/fragment (SPA state changes keep it). */
    static String pageKey(String url) {
        if (url == null) return "";
        return url.replaceAll("[?#].*$", "");
    }

    static String toggleKey(String pageKey, String title) {
        return pageKey + "|" + title.replaceAll("\\s+", " ").trim().toLowerCase(java.util.Locale.ROOT);
    }

    /**
     * True when clicking this item would toggle it OFF: it was already clicked effectively on the
     * same page AND the live page still shows it as chosen — the element is marked selected, or
     * (popup row) its title is listed on the page outside the popup, as added dependencies are.
     * Without that live evidence (it was removed meanwhile) the click is allowed.
     */
    static boolean isDoubleToggle(Set<String> toggledItems, String pageKey, String title,
            boolean targetSelected, boolean targetInPopup, boolean shownOutsidePopup) {
        if (title == null || title.isBlank() || !toggledItems.contains(toggleKey(pageKey, title))) return false;
        return targetSelected || (targetInPopup && shownOutsidePopup);
    }

    /**
     * A terminal-sounding label on a trigger that only opens a popup/modal/menu (e.g. tlauncher's
     * "DOWNLOAD TL", href="#dPopup", which opens "Select platform"): pre-flight must not block it,
     * or the agent can never open the popup that holds the real final button. Detected from the
     * element's own attributes (aria-haspopup, data-(bs-)toggle, raw href="#id") or a resolved
     * href that only adds a fragment to the current page. Note: "popup": true in the element list
     * means INSIDE an open popup — real final buttons live there, so that flag does not skip.
     */
    static boolean opensPopupInstead(DomElement e, String pageUrl) {
        if (e == null) return false;
        if (e.isOpensPopup()) return true;
        String href = e.getHref();
        if (href == null || pageUrl == null) return false;
        int hash = href.indexOf('#');
        if (hash < 0 || hash == href.length() - 1) return false;   // no fragment, or a bare "#"
        String base = href.substring(0, hash), page = pageUrl.replaceAll("#.*$", "");
        return base.equals(page) || base.isEmpty();
    }

    // ── Pre-flight cross-check (deterministic, exact-token matching) ─────────

    /** Visible-text budget for the pre-flight page state (lower sections such as Dependencies must fit). */
    static final int PREFLIGHT_TEXT_LIMIT = 6000;

    /** Words that describe a problem rather than name a requirement ("Spring Web dependency missing"). */
    private static final java.util.Set<String> PREFLIGHT_FILLER = java.util.Set.of(
        "missing", "not", "no", "wrong", "incorrect", "added", "add", "selected", "select", "chosen", "checked",
        "included", "present", "set", "is", "are", "was", "were", "be", "been", "has", "have", "the", "a", "an",
        "of", "to", "in", "on", "as", "for", "instead", "but", "currently", "page", "list", "item", "items",
        "dependency", "dependencies", "version", "option", "value", "field", "should", "expected", "requested",
        "required", "shows", "shown", "it", "its", "with", "and", "or", "=", "-", "found");

    /** Lowercase; keep letters, digits and . + # - inside tokens; everything else separates tokens. */
    static List<String> preflightTokens(String s) {
        List<String> out = new ArrayList<>();
        if (s == null) return out;
        for (String t : s.toLowerCase(java.util.Locale.ROOT).split("[^a-z0-9.+#-]+")) {
            t = t.replaceAll("^[.\\-]+|[.\\-]+$", ""); // sentence punctuation, not 4.0.11's dots
            if (!t.isEmpty()) out.add(t);
        }
        return out;
    }

    /** Value-like token: has a digit or an inner dot (4.0.11, 25, vinam.test). */
    private static boolean isSpecificToken(String t) {
        return t.matches(".*\\d.*") || t.matches("[a-z0-9]+(\\.[a-z0-9]+)+");
    }

    private static String fillerFreePhrase(List<String> tokens) {
        return String.join(" ", tokens.stream().filter(t -> !PREFLIGHT_FILLER.contains(t)).toList());
    }

    /**
     * Cross-checks the verifier's "missing" list against live DOM evidence ("Group = Option",
     * "Label = value", confirmed item titles) and returns only the items still unresolved.
     * Matching is exact on normalized tokens/phrases — never substring ("4.0.1" ≠ "4.0.11",
     * "Spring Web" ≠ "Spring Web Services"). Per item (split on , ; and "and"), each part:
     * <ul>
     * <li>required values = its value-like tokens that the goal also contains, plus the value the goal
     *     gives right after a setting word the part names ("Spring Boot 4.2.2" → goal "boot 4.0.11"
     *     → 4.0.11). Resolved iff every required value is an exact token of the live evidence;</li>
     * <li>value-like tokens but no required value → the goal never asks for it (a site default such
     *     as "Java 25") → resolved;</li>
     * <li>no value-like tokens → its filler-free phrase must equal a filler-free evidence value
     *     ("Spring Web dependency" ↔ confirmed "Spring Web").</li>
     * </ul>
     * Anything unresolved stays, so a genuinely missing requested setting still blocks.
     */
    static List<String> unresolvedPreflightMissing(String goal, List<String> missing, List<String> evidence) {
        List<String> goalTokens = preflightTokens(goal);
        java.util.Set<String> evidenceTokens = new java.util.HashSet<>();
        java.util.Set<String> evidencePhrases = new java.util.HashSet<>();
        for (String e : evidence == null ? List.<String>of() : evidence) {
            int eq = e.indexOf(" = ");
            String value = eq >= 0 ? e.substring(eq + 3) : e;
            List<String> vt = preflightTokens(value);
            evidenceTokens.addAll(vt);
            if (!vt.isEmpty()) {
                evidencePhrases.add(String.join(" ", vt));
                evidencePhrases.add(fillerFreePhrase(vt));
            }
        }
        List<String> out = new ArrayList<>();
        for (String item : missing == null ? List.<String>of() : missing) {
            boolean resolved = true;
            for (String rawPart : item.split("[,;]|\\band\\b")) {
                List<String> tokens = preflightTokens(rawPart);
                if (tokens.isEmpty()) continue;
                if (!partResolved(tokens, goalTokens, evidenceTokens, evidencePhrases)) { resolved = false; break; }
            }
            if (!resolved || preflightTokens(item).isEmpty()) out.add(item);
        }
        return out;
    }

    private static boolean partResolved(List<String> tokens, List<String> goalTokens,
            java.util.Set<String> evidenceTokens, java.util.Set<String> evidencePhrases) {
        java.util.Set<String> required = new java.util.LinkedHashSet<>();
        boolean hasSpecific = false;
        for (String t : tokens) {
            if (isSpecificToken(t)) {
                hasSpecific = true;
                if (goalTokens.contains(t)) required.add(t);
            } else if (!PREFLIGHT_FILLER.contains(t)) {
                // the goal's value for this setting: first non-filler token after the word, if value-like
                for (int i = 0; i < goalTokens.size(); i++) {
                    if (!goalTokens.get(i).equals(t)) continue;
                    for (int j = i + 1; j < goalTokens.size() && j <= i + 3; j++) {
                        String next = goalTokens.get(j);
                        if (PREFLIGHT_FILLER.contains(next)) continue;
                        if (isSpecificToken(next)) required.add(next);
                        break;
                    }
                }
            }
        }
        if (!required.isEmpty()) return evidenceTokens.containsAll(required);
        if (hasSpecific) return true; // values the goal never asks for: a site default
        String phrase = fillerFreePhrase(tokens);
        return !phrase.isEmpty() && evidencePhrases.contains(phrase);
    }

    /** Titles of popup/toggle items clicked on this page (normalized, from the double-toggle record). */
    static List<String> toggledTitles(java.util.Set<String> toggledItems, String pageKey) {
        String prefix = pageKey + "|";
        List<String> out = new ArrayList<>();
        for (String k : toggledItems) if (k.startsWith(prefix)) out.add(k.substring(prefix.length()));
        return out;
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
    private boolean confirmSafetyGate(Page page, String label) {
        hudStatus(page, "Waiting for your confirmation…");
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
                highlightTarget(page, target, action.getUid(), "hand");
                hudOp(page, "ripple");
                safeClick(page, locator, action.getUid());
                hudOp(page, "arrow");
            }

            case "select" -> {
                return selectOption(getLocator(page, action.getUid()), action.getValue());
            }

            case "scroll" -> {
                boolean byUid = action.getUid() != null && !action.getUid().isBlank();
                Map<String, Object> mode = new HashMap<>();
                mode.put("op", "scroll");
                if (byUid) mode.put("uid", action.getUid());
                else mode.put("dir", action.getValue() != null && action.getValue().toLowerCase().contains("up")
                    ? "up" : "down");
                hud(page, mode);
                try {
                    if (byUid) {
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
                } finally {
                    hudOp(page, "arrow");
                }
            }

            case "fill" -> {
                Locator locator = getLocator(page, action.getUid());
                if (isTag(action.getUid(), elements, "select")) // native dropdown: choose, don't type
                    return selectOption(locator, action.getValue());
                locator.scrollIntoViewIfNeeded();
                highlightTarget(page, target, action.getUid(), "arrow");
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
        if ("click".equals(act) || "fill".equals(act)) highlightPoint(page, x, y, "click".equals(act) ? "hand" : "arrow");

        switch (act) {
            case "click" -> {
                hudOp(page, "ripple");
                page.mouse().click(x, y);
                hudOp(page, "arrow");
            }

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
    private void highlightTarget(Page page, DomElement el, String uid, String cursorMode) {
        if (isVisionElement(el)) {
            if (el.getCenterX() == null || el.getCenterY() == null) return;
            double[] pt = visionViewportPoint(page, el); // scrolls a swept detection into view
            highlightPoint(page, pt[0], pt[1], cursorMode);
            return;
        }
        if (uid == null || uid.isBlank()) return;
        Map<String, Object> arg = new HashMap<>();
        arg.put("uid", uid);
        drawHighlight(page, arg, cursorMode);
    }

    /** Highlight box centered on a viewport point (vision targets). */
    private void highlightPoint(Page page, double x, double y, String cursorMode) {
        Map<String, Object> arg = new HashMap<>();
        arg.put("x", x - 20);
        arg.put("y", y - 14);
        arg.put("w", 40);
        arg.put("h", 28);
        drawHighlight(page, arg, cursorMode);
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

    private void drawHighlight(Page page, Map<String, Object> arg, String cursorMode) {
        // Glide the HUD cursor to the target's viewport center first (same box the outline uses)
        Map<String, Object> move = new HashMap<>(arg);
        move.put("op", "move");
        move.put("mode", cursorMode);
        if (hud(page, move) != null) page.waitForTimeout(CURSOR_GLIDE_MS);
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

    // ── Agent HUD + cursor overlay (Mirage Amber) ────────────────────────────

    /**
     * Installs (idempotently) and drives {@code #aether-overlay-root}: a bottom-center smoked-glass
     * status pill and a 3-mode cursor (arrow / hand / scroll capsule) with a trail dot. The root is
     * click-through (pointer-events:none) and its contents live in a closed shadow root, so page
     * scripts, SnapshotEngine queries and getByText never see them; SnapshotEngine additionally
     * skips the root explicitly, ignores it in the change tracker and hides it in Mirage screenshots.
     * Every call re-injects the overlay if a navigation or SPA re-render removed it.
     * Returns the cursor position [x, y], or null when nothing was drawn.
     */
    private static final String HUD_JS = """
a => {
    try {
        if (window.top !== window) return null;          // top frame only
        const ID = 'aether-overlay-root';
        let api = window.__aetherHud;
        if (!api || !api.host.isConnected || document.getElementById(ID) !== api.host) {
            const parent = document.body || document.documentElement;
            if (!parent) return null;
            const stale = document.getElementById(ID);
            if (stale) stale.remove();

            const host = document.createElement('div');
            host.id = ID;
            host.setAttribute('data-aether-ignore', 'true');
            host.setAttribute('aria-hidden', 'true');
            host.style.cssText = 'position:fixed;left:0;top:0;width:0;height:0;overflow:visible;'
                + 'pointer-events:none;z-index:2147483647;'
                + '--aether-grad-from:#fbbf24;--aether-grad-to:#ea580c;--aether-accent:#f59e0b;'
                + '--aether-stroke:#fffbeb;--aether-glow:rgba(245,158,11,0.50);';
            // Closed shadow root: page scripts, querySelectorAll, getByText and the page-change
            // MutationObserver cannot see inside it
            const root = host.attachShadow({ mode: 'closed' });

            const css = `
                * { box-sizing: border-box; }
                .hud { position: fixed; left: 50%; bottom: 24px; transform: translateX(-50%);
                    display: flex; align-items: center; gap: 10px; max-width: min(720px, calc(100vw - 32px));
                    padding: 9px 16px 9px 12px; border-radius: 999px; pointer-events: none;
                    background: linear-gradient(135deg, rgba(15, 23, 42, 0.80), rgba(15, 23, 42, 0.68));
                    -webkit-backdrop-filter: blur(16px) saturate(160%);
                    backdrop-filter: url(#aether-glass-refract) blur(16px) saturate(160%);
                    border: 1px solid rgba(255, 255, 255, 0.20);
                    box-shadow: 0 14px 40px rgba(0, 0, 0, 0.35), inset 0 1px 0 rgba(255, 255, 255, 0.25);
                    font: 500 14px/1.35 -apple-system, BlinkMacSystemFont, "Segoe UI", Inter, Roboto, sans-serif;
                    color: #f8fafc; -webkit-font-smoothing: antialiased; letter-spacing: 0.1px;
                    opacity: 0; transition: opacity 300ms ease; }
                .hud.on { opacity: 1; }
                .dot { flex: none; width: 8px; height: 8px; border-radius: 50%;
                    background: var(--aether-accent); animation: aether-pulse 1.6s ease-out infinite; }
                @keyframes aether-pulse {
                    0%   { box-shadow: 0 0 0 0 rgba(245, 158, 11, 0.60); }
                    70%  { box-shadow: 0 0 0 8px rgba(245, 158, 11, 0); }
                    100% { box-shadow: 0 0 0 0 rgba(245, 158, 11, 0); } }
                .badge { flex: none; padding: 2px 8px; border-radius: 999px; font-size: 12px; font-weight: 600;
                    color: #fef3c7; background: rgba(245, 158, 11, 0.22); border: 1px solid rgba(251, 191, 36, 0.45); }
                .badge:empty { display: none; }
                .text { white-space: nowrap; overflow: hidden; text-overflow: ellipsis; transition: opacity 160ms ease; }
                .text.swap { opacity: 0; }

                .cursor, .trail { position: fixed; left: 0; top: 0; width: 0; height: 0; will-change: transform; }
                .cursor { transition: transform 560ms cubic-bezier(0.22, 1, 0.36, 1); }
                .trail { transition: transform 720ms ease; }
                .trail::before { content: ""; position: absolute; left: -4px; top: -4px; width: 8px; height: 8px;
                    border-radius: 50%; opacity: 0.6;
                    background: linear-gradient(135deg, var(--aether-grad-from), var(--aether-grad-to));
                    box-shadow: 0 0 6px var(--aether-glow), 0 1px 2px rgba(0, 0, 0, 0.35); }
                .hidden { opacity: 0 !important; }

                .m { position: absolute; opacity: 0; transform: scale(1.15, 0.32);
                    filter: blur(4px) drop-shadow(0 0 6px var(--aether-glow)) drop-shadow(0 2px 3px rgba(0, 0, 0, 0.45));
                    transition: opacity 180ms ease-in, transform 180ms ease-in, filter 180ms ease-in; }
                .m.active { opacity: 1; transform: scale(1);
                    filter: blur(0px) drop-shadow(0 0 6px var(--aether-glow)) drop-shadow(0 2px 3px rgba(0, 0, 0, 0.45));
                    transition: opacity 420ms ease-out 60ms, transform 420ms cubic-bezier(0.34, 1.56, 0.64, 1) 60ms,
                                filter 420ms ease-out 60ms; }
                .arrow { left: -3px; top: -2.5px; transform-origin: 3px 2.5px; }
                .hand  { left: -9.5px; top: -1.5px; transform-origin: 9.5px 1.5px; }
                .capsule { left: -11px; top: -24px; width: 22px; height: 48px; border-radius: 11px;
                    transform-origin: 11px 24px; overflow: hidden;
                    background: linear-gradient(180deg, rgba(15, 23, 42, 0.72), rgba(15, 23, 42, 0.56));
                    border: 1.5px solid var(--aether-stroke);
                    -webkit-backdrop-filter: blur(8px) saturate(150%); backdrop-filter: blur(8px) saturate(150%); }
                .orb { position: absolute; left: 50%; top: 6px; width: 8px; height: 8px; margin-left: -4px;
                    border-radius: 50%; background: radial-gradient(circle at 35% 35%, #fde68a, var(--aether-accent) 55%, var(--aether-grad-to));
                    box-shadow: 0 0 8px var(--aether-glow); opacity: 0.3; }
                .capsule.active .orb { animation: aether-orb-down 900ms cubic-bezier(0.45, 0, 0.55, 1) 180ms infinite; }
                .capsule.active[data-dir="up"] .orb { animation-name: aether-orb-up; }
                @keyframes aether-orb-down { 0% { transform: translateY(0); opacity: 0.25; } 30% { opacity: 1; }
                    100% { transform: translateY(26px); opacity: 0.25; } }
                @keyframes aether-orb-up { 0% { transform: translateY(26px); opacity: 0.25; } 30% { opacity: 1; }
                    100% { transform: translateY(0); opacity: 0.25; } }

                .ripple { position: fixed; width: 0; height: 0; }
                .ripple::before { content: ""; position: absolute; left: -22px; top: -22px; width: 44px; height: 44px;
                    border-radius: 50%; border: 2px solid var(--aether-accent);
                    background: radial-gradient(circle, rgba(245, 158, 11, 0.28), rgba(245, 158, 11, 0) 70%);
                    box-shadow: 0 0 10px var(--aether-glow);
                    animation: aether-ripple 560ms cubic-bezier(0.22, 1, 0.36, 1) forwards; }
                @keyframes aether-ripple { from { transform: scale(0.2); opacity: 1; } to { transform: scale(1.35); opacity: 0; } }
            `;
            try {
                const sheet = new CSSStyleSheet();      // CSSOM: allowed under strict style-src CSP
                sheet.replaceSync(css);
                root.adoptedStyleSheets = [sheet];
            } catch (e) {
                const style = document.createElement('style');
                style.textContent = css;
                root.appendChild(style);
            }

            // DOM built without innerHTML (Trusted Types pages reject it)
            const SVG = 'http://www.w3.org/2000/svg';
            const el = (tag, cls, attrs, ns) => {
                const n = ns ? document.createElementNS(ns, tag) : document.createElement(tag);
                if (cls) n.setAttribute('class', cls);
                if (attrs) for (const k in attrs) n.setAttribute(k, attrs[k]);
                return n;
            };
            const grad = (id) => {
                const g = el('linearGradient', null, { id: id, x1: '0', y1: '0', x2: '1', y2: '1' }, SVG);
                g.appendChild(el('stop', null, { offset: '0', 'stop-color': '#fbbf24' }, SVG));
                g.appendChild(el('stop', null, { offset: '1', 'stop-color': '#ea580c' }, SVG));
                return g;
            };

            // Hidden refraction filter for the HUD glass
            const fsvg = el('svg', null, { width: '0', height: '0', style: 'position:absolute' }, SVG);
            const filter = el('filter', null, { id: 'aether-glass-refract', x: '0', y: '0', width: '100%', height: '100%' }, SVG);
            filter.appendChild(el('feTurbulence', null, { type: 'fractalNoise', baseFrequency: '0.012 0.03',
                numOctaves: '2', seed: '7', result: 'noise' }, SVG));
            filter.appendChild(el('feDisplacementMap', null, { in: 'SourceGraphic', in2: 'noise', scale: '14',
                xChannelSelector: 'R', yChannelSelector: 'G' }, SVG));
            const defs = el('defs', null, null, SVG);
            defs.appendChild(filter);
            fsvg.appendChild(defs);
            root.appendChild(fsvg);

            const hud = el('div', 'hud');
            const badge = el('span', 'badge');
            const text = el('span', 'text');
            hud.appendChild(el('span', 'dot'));
            hud.appendChild(badge);
            hud.appendChild(text);

            const shapeSvg = (cls, gid, d) => {
                const s = el('svg', 'm ' + cls, { width: '24', height: '24', viewBox: '0 0 24 24' }, SVG);
                const defs2 = el('defs', null, null, SVG);
                defs2.appendChild(grad(gid));
                s.appendChild(defs2);
                s.appendChild(el('path', null, { d: d, fill: 'url(#' + gid + ')', stroke: '#fffbeb',
                    'stroke-width': '1.4', 'stroke-linejoin': 'round' }, SVG));
                return s;
            };
            const arrow = shapeSvg('arrow', 'aether-g-arrow',
                'M3 2.9C3 2.3 3.6 1.9 4.1 2.2L20 11.7C20.6 12.1 20.4 13 19.7 13.1L13.6 14.2C13.2 14.3 12.9 14.5 '
                + '12.7 14.9L9.9 20.6C9.6 21.2 8.7 21.1 8.6 20.4Z');
            const hand = shapeSvg('hand', 'aether-g-hand',
                'M9.5 1.5C10.6 1.5 11.5 2.4 11.5 3.5V9.7L12.1 9.6C13.1 9.4 14.1 10 14.4 10.9L14.5 11.2L15 11.1'
                + 'C16 10.9 17 11.5 17.3 12.5L17.4 12.7L17.8 12.6C18.9 12.5 19.9 13.3 20 14.4L20.4 18'
                + 'C20.7 20.9 19.1 22.6 16.4 22.6H12.8C11 22.6 9.4 21.7 8.4 20.2L4.3 15.6C3.7 14.8 3.8 13.6 '
                + '4.6 13C5.4 12.4 6.5 12.5 7.2 13.2L7.5 13.5V3.5C7.5 2.4 8.4 1.5 9.5 1.5Z');
            const capsule = el('div', 'm capsule', { 'data-dir': 'down' });
            capsule.appendChild(el('div', 'orb'));

            const cursor = el('div', 'cursor hidden');
            cursor.appendChild(arrow);
            cursor.appendChild(hand);
            cursor.appendChild(capsule);
            const trail = el('div', 'trail hidden');
            root.appendChild(trail);
            root.appendChild(cursor);
            root.appendChild(hud);
            parent.appendChild(host);

            const shapes = { arrow: arrow, hand: hand, scroll: capsule };
            api = {
                host: host, x: 0, y: 0, mode: '',
                place(x, y, instant) {
                    api.x = x; api.y = y;
                    const t = 'translate3d(' + x + 'px,' + y + 'px,0)';
                    for (const n of [cursor, trail]) {
                        if (instant) n.style.transition = 'none';
                        n.style.transform = t;
                        if (instant) { void n.offsetWidth; n.style.transition = ''; }
                        n.classList.remove('hidden');
                    }
                },
                setMode(m, dir) {
                    if (!shapes[m]) m = 'arrow';
                    if (m === 'scroll') capsule.setAttribute('data-dir', dir === 'up' ? 'up' : 'down');
                    if (m === api.mode) return;
                    api.mode = m;
                    for (const k in shapes) shapes[k].classList.toggle('active', k === m);
                },
                status(t, b) {
                    hud.classList.add('on');
                    badge.textContent = b || '';
                    t = t || '';
                    if (text.textContent === t) return;
                    text.classList.add('swap');
                    setTimeout(() => { text.textContent = t; text.classList.remove('swap'); }, 150);
                },
                ripple() {
                    const r = el('div', 'ripple');
                    r.style.transform = 'translate3d(' + api.x + 'px,' + api.y + 'px,0)';
                    root.appendChild(r);
                    setTimeout(() => r.remove(), 700);
                }
            };
            Object.defineProperty(window, '__aetherHud', { value: api, configurable: true, writable: true, enumerable: false });
            // Start where the cursor was on the previous page (or low-center) without gliding
            const sx = a.lastX >= 0 ? Math.min(a.lastX, innerWidth - 4) : innerWidth / 2;
            const sy = a.lastY >= 0 ? Math.min(a.lastY, innerHeight - 4) : innerHeight * 0.62;
            api.place(sx, sy, true);
            api.setMode('arrow');
        }

        const center = uid => {
            const t = document.querySelector('[data-aether-id="' + uid + '"]');
            if (!t) return null;
            const r = t.getBoundingClientRect();
            if (!r.width || !r.height) return null;
            return [r.left + r.width / 2, r.top + r.height / 2];
        };
        switch (a.op) {
            case 'status': api.status(a.text, a.badge); break;
            case 'move': {
                let p = a.uid ? center(a.uid) : [a.x + (a.w || 0) / 2, a.y + (a.h || 0) / 2];
                if (!p || !isFinite(p[0]) || !isFinite(p[1])) return null;
                p = [Math.max(0, Math.min(innerWidth - 1, p[0])), Math.max(0, Math.min(innerHeight - 1, p[1]))];
                api.setMode(a.mode);
                api.place(p[0], p[1], false);
                break;
            }
            case 'ripple': api.ripple(); break;
            case 'scroll': {
                let dir = a.dir;
                if (a.uid) { const p = center(a.uid); dir = p && p[1] < 0 ? 'up' : 'down'; }
                api.setMode('scroll', dir);
                break;
            }
            default: api.setMode('arrow');
        }
        return [api.x, api.y];
    } catch (e) {
        return null; // restricted page (PDF viewer, chrome://, CSP oddities): the HUD is cosmetic
    }
}
        """;

    /** Runs one HUD op ({@code op}: status | move | ripple | scroll | arrow). Never throws. */
    private Object hud(Page page, Map<String, Object> arg) {
        if (!hudEnabled || page == null) return null;
        try {
            if (page.isClosed()) return null;
            arg.put("lastX", cursorX);
            arg.put("lastY", cursorY);
            Object r = page.evaluate(HUD_JS, arg);
            if (r instanceof List<?> xy && xy.size() == 2
                    && xy.get(0) instanceof Number nx && xy.get(1) instanceof Number ny) {
                cursorX = nx.doubleValue();
                cursorY = ny.doubleValue();
            }
            return r;
        } catch (Exception ignored) {
            return null; // about:blank, PDFs, mid-navigation: cosmetic only, never abort the run
        }
    }

    private void hudOp(Page page, String op) {
        Map<String, Object> arg = new HashMap<>();
        arg.put("op", op);
        hud(page, arg);
    }

    /** Updates the HUD text and the step badge (from the current plan step). */
    private void hudStatus(Page page, String text) {
        Map<String, Object> arg = new HashMap<>();
        arg.put("op", "status");
        arg.put("text", text);
        arg.put("badge", hudBadge(llmClient.getCurrentPlanStep()));
        hud(page, arg);
    }

    private static final java.util.regex.Pattern PLAN_STEP_PREFIX =
        java.util.regex.Pattern.compile("^Step (\\d+)/(\\d+):?\\s*");

    /** "Step 2/9: Add Spring Web" → "Step 2/9"; "Done" once the plan is exhausted; else "". */
    static String hudBadge(String planStep) {
        if (planStep == null) return "";
        var m = PLAN_STEP_PREFIX.matcher(planStep);
        if (m.find()) return "Step " + m.group(1) + "/" + m.group(2);
        return planStep.startsWith("Plan complete") ? "Done" : "";
    }

    /** Short human status for an action, e.g. "Filling Group → vinam.test", "Adding Spring Web…". */
    static String hudActionText(String act, String label, String value, String planStep) {
        String l = clip(label == null ? "" : label.split(" \\| ")[0], 40);
        String v = clip(value == null ? "" : value, 32);
        return switch (act == null ? "" : act) {
            case "fill"     -> "Filling " + (l.isBlank() ? "field" : l) + " → " + v;
            case "click"    -> clickVerb(planStep) + " " + (l.isBlank() ? "element" : l) + "…";
            case "select"   -> "Selecting " + v + (l.isBlank() ? "" : " in " + l);
            case "press"    -> "Pressing " + (v.isBlank() ? "Enter" : v);
            case "scroll"   -> !l.isBlank() ? "Scrolling to " + l + "…"
                               : "Scrolling " + (v.toLowerCase().contains("up") ? "up" : "down") + "…";
            case "navigate" -> "Opening " + hostOf(value) + "…";
            default         -> "Working…";
        };
    }

    /** Verb for a click from the plan step's first word: "Add Spring Web" → "Adding". */
    private static String clickVerb(String planStep) {
        String s = planStep == null ? "" : PLAN_STEP_PREFIX.matcher(planStep).replaceFirst("").trim();
        String first = s.isEmpty() ? "" : s.split("\\s+")[0].toLowerCase();
        return switch (first) {
            case "add"    -> "Adding";
            case "select" -> "Selecting";
            case "choose" -> "Choosing";
            case "open"   -> "Opening";
            case "expand" -> "Expanding";
            case "toggle" -> "Toggling";
            default       -> "Clicking";
        };
    }

    private static String hostOf(String url) {
        try { String h = java.net.URI.create(url).getHost(); return h == null ? clip(url, 40) : h; }
        catch (Exception e) { return clip(url == null ? "" : url, 40); }
    }

    private static String clip(String s, int max) {
        String t = s.replaceAll("\\s+", " ").trim();
        return t.length() <= max ? t : t.substring(0, max - 1).trim() + "…";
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
