package com.web_auto.self_test.service;

import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.BrowserType;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import com.microsoft.playwright.options.LoadState;
import com.web_auto.self_test.model.AgentAction;
import com.web_auto.self_test.model.DomElement;

/**
 * AETHER Agent Execution Loop - v2.0 Pro
 */
@Service
public class ExecutionLoopService {

    private final SnapshotEngine snapshotEngine;
    private final LocatorResolver locatorResolver;
    private final LlmClient llmClient;

    @Value("${aether.agent.max-steps:25}")
    private int maxSteps;

    @Value("${aether.agent.headless:false}")
    private boolean headless;

    private String lastActionKey = "";
    private int repeatCount = 0;
    private final List<String> lastThreeActions = new ArrayList<>();
    private final List<String> completedGoals = new ArrayList<>();
    private final List<String> remainingGoals = new ArrayList<>();

    public ExecutionLoopService(SnapshotEngine snapshotEngine, 
                                LocatorResolver locatorResolver, 
                                LlmClient llmClient) {
        this.snapshotEngine = snapshotEngine;
        this.locatorResolver = locatorResolver;
        this.llmClient = llmClient;
    }

    public void runAutomation(String goal) {
        System.out.println("\n🚀 AETHER Agent v2.0 - Goal: " + goal);

        remainingGoals.addAll(parseGoalIntoSteps(goal));
        System.out.println("📋 Sub-goals: " + remainingGoals);

        try (Playwright playwright = Playwright.create()) {
            BrowserContext context = createStealthContext(playwright);
            Page page = context.newPage();
            applyStealthScripts(page);

            for (int step = 1; step <= maxSteps; step++) {

                if (page.isClosed()) {
                    System.out.println("🔄 Browser crashed, restarting...");
                    page = context.newPage();
                    applyStealthScripts(page);
                }

                String currentUrl = page.url();
                System.out.println("\n━━━ [STEP " + step + "/" + maxSteps + " | " + currentUrl + "] " + "━".repeat(40));

             // NEW:
                List<DomElement> rawElements = snapshotEngine.captureInteractiveElements(page);

                // Bootstrap: about:blank has 0 elements — that's OK, LLM decides the URL
                boolean isBootstrap = currentUrl == null || currentUrl.isBlank() 
                    || currentUrl.equals("about:blank");

                if (rawElements.isEmpty() && !isBootstrap) {
                    System.out.println("⚠️  0 elements captured - scrolling...");
                    page.evaluate("() => window.scrollTo(0, document.body.scrollHeight)");
                    page.waitForTimeout(1500);
                    rawElements = snapshotEngine.captureInteractiveElements(page);
                    if (rawElements.isEmpty()) {
                        System.out.println("❌ Still 0 elements after scroll. Stopping.");
                        break;
                    }
                }

                List<DomElement> rankedElements = rankAndFilterElements(rawElements, goal);
                System.out.println("📊 Elements: " + rawElements.size() + " raw -> " + rankedElements.size() + " ranked");

                AgentAction action = llmClient.getNextAction(
                    goal, currentUrl, rankedElements, buildHistoryContext(), 
                    completedGoals, remainingGoals
                );

                String act = action.getAction() == null ? "" : action.getAction().toLowerCase();
                String uid = action.getUid();
                String val = action.getValue();

                System.out.println("🤖 LLM: [" + act.toUpperCase() + "] uid=" + uid + " val=" + 
                    (val != null && val.length() > 30 ? val.substring(0, 30) + "..." : val));

                if ("complete".equals(act)) {
                    if (remainingGoals.isEmpty()) {
                        System.out.println("✅ ALL GOALS COMPLETE - shutting down.");
                        context.close();
                        return;
                    }
                    System.out.println("❌ Completion REJECTED - remaining: " + remainingGoals);
                    continue;
                }

                String actionKey = act + "|" + uid + "|" + val;
                if (actionKey.equals(lastActionKey)) {
                    repeatCount++;
                    if (repeatCount >= 2) {
                        System.out.println("⚠️  REPEAT DETECTED (" + repeatCount + "x) - forcing variation...");
                        action = llmClient.getNextAction(
                            goal, currentUrl, rankedElements, buildHistoryContext(),
                            completedGoals, remainingGoals, 
                            "\n⚠️ CRITICAL: Your last action was repeated and had NO EFFECT. " +
                            "You MUST choose a DIFFERENT element. Do NOT use " + uid + "."
                        );
                        act = action.getAction() == null ? "" : action.getAction().toLowerCase();
                        uid = action.getUid();
                        val = action.getValue();
                        repeatCount = 0;
                    }
                } else {
                    repeatCount = 0;
                    lastActionKey = actionKey;
                }

                lastThreeActions.add(actionKey);
                if (lastThreeActions.size() > 3) lastThreeActions.remove(0);

                try {
                    executeAction(page, action, act, rankedElements);
                    updateGoals(act, val, page.url());
                    page.waitForTimeout(ThreadLocalRandom.current().nextInt(1200, 2000));

                } catch (Exception e) {
                    System.err.println("⚠️  Execution failed: " + e.getMessage().split("\n")[0]);
                }
            }

            System.out.println("\n⛔ Max steps reached. Remaining goals: " + remainingGoals);
            context.close();

        } catch (Exception e) {
            System.err.println("❌ Fatal error: " + e.getMessage());
            e.printStackTrace();
        }
    }

    private void executeAction(Page page, AgentAction action, String act, List<DomElement> elements) {
        switch (act) {
            case "navigate" -> {
                System.out.println("🌐 Navigating to: " + action.getValue());
                page.navigate(action.getValue());
                safeWait(page);
                markGoalComplete("open");
                markGoalComplete("navigate");
            }
            case "click" -> {
                String label = labelOf(elements, action.getUid());
                System.out.println("🖱️  Clicking: " + label);
                safeClick(page, action.getUid());
                safeWait(page);
                if (label.toLowerCase().contains("search")) markGoalComplete("search");
                if (label.toLowerCase().contains("play")) markGoalComplete("play");
            }
            case "fill" -> {
                String label = labelOf(elements, action.getUid());
                String val = action.getValue() != null ? action.getValue() : "";
                System.out.println("✏️  Filling \"" + label + "\" -> " + val);

                Locator locator = locatorResolver.resolve(page, action.getUid());
                safeFill(locator, val);

                if (isSearchContext(elements, action.getUid())) {
                    System.out.println("↵  Auto-submitting Enter...");
                    locator.press("Enter");
                    safeWait(page);
                    markGoalComplete("search");
                }
            }
            case "press" -> {
                String key = action.getValue() != null ? action.getValue() : "Enter";
                if (action.getUid() != null && !action.getUid().isBlank()) {
                    System.out.println("⌨️  Pressing " + key + " on element");
                    locatorResolver.resolve(page, action.getUid()).press(key);
                } else {
                    System.out.println("⌨️  Pressing " + key + " globally");
                    page.keyboard().press(key);
                }
                page.waitForTimeout(800);
            }
            default -> System.out.println("⚠️  Unknown action: " + act);
        }
    }

    private void safeClick(Page page, String uid) {
        Locator locator = locatorResolver.resolve(page, uid);
        boolean clicked = false;

        try {
            locator.scrollIntoViewIfNeeded();
            page.waitForTimeout(randomMs(80, 200));
            locator.hover();
            page.waitForTimeout(randomMs(100, 300));
            locator.click();
            clicked = true;
        } catch (Exception e) {
            System.out.println("⚠️  Standard click failed: " + e.getMessage().split("\n")[0]);
        }

        if (!clicked) {
            try {
                System.out.println("🔄 Force click...");
                locator.click(new Locator.ClickOptions().setForce(true));
                clicked = true;
            } catch (Exception e) {
                System.out.println("⚠️  Force click failed: " + e.getMessage().split("\n")[0]);
            }
        }

        if (!clicked) {
            try {
                System.out.println("🔄 JS click...");
                page.evaluate("""
                    (selector) => {
                        const el = document.querySelector(selector);
                        if (!el) return;
                        const rect = el.getBoundingClientRect();
                        const cx = rect.left + rect.width / 2;
                        const cy = rect.top + rect.height / 2;
                        ['mousedown','mouseup','click'].forEach(type =>
                            el.dispatchEvent(new MouseEvent(type, {
                                bubbles: true, cancelable: true,
                                clientX: cx, clientY: cy
                            }))
                        );
                    }
                    """, "[data-aether-id='" + uid + "']");
                clicked = true;
            } catch (Exception e) {
                System.out.println("❌ All click methods failed for: " + uid);
                throw new RuntimeException("Click failed: " + uid);
            }
        }
    }

    private void safeFill(Locator locator, String value) {
        try {
            locator.scrollIntoViewIfNeeded();
            locator.click();
            locator.fill("");
            int delay = ThreadLocalRandom.current().nextInt(40, 111);
            locator.pressSequentially(value, 
                new Locator.PressSequentiallyOptions().setDelay(delay));
        } catch (Exception e) {
            System.out.println("⚠️  Fill failed: " + e.getMessage());
            throw e;
        }
    }

    private List<DomElement> rankAndFilterElements(List<DomElement> elements, String goal) {
        String[] goalWords = goal.toLowerCase().split("\\s+");
        boolean alreadySearched = !completedGoals.isEmpty() && 
            completedGoals.stream().anyMatch(g -> g.contains("search"));

        return elements.stream()
            .map(e -> Map.entry(e, scoreElement(e, goalWords, alreadySearched)))
            .filter(e -> e.getValue() > 0)
            .sorted((a, b) -> b.getValue() - a.getValue())
            .limit(30)
            .map(Map.Entry::getKey)
            .toList();
    }

    private int scoreElement(DomElement e, String[] goalWords, boolean alreadySearched) {
        int score = 0;
        String label = (e.getText() + " " + e.getPlaceholder() + " " + 
                       e.getAriaLabel() + " " + e.getValue()).toLowerCase();
        String tag = e.getTag() != null ? e.getTag().toLowerCase() : "";
        String type = e.getType() != null ? e.getType().toLowerCase() : "";
        String role = e.getRole() != null ? e.getRole().toLowerCase() : "";

        for (String word : goalWords) {
            if (word.length() > 2 && label.contains(word)) score += 15;
        }

        switch (tag) {
            case "input", "textarea" -> score += alreadySearched ? 20 : 100;
            case "button" -> score += alreadySearched ? 90 : 70;
            case "a" -> score += alreadySearched ? 85 : 40;
            case "select" -> score += 50;
            default -> score += 5;
        }

        if (type.equals("search") || role.contains("search") || role.contains("searchbox")) 
            score += 50;
        if (label.contains("search")) score += 30;
        if (label.contains("submit")) score += 20;
        if (label.contains("play")) score += 25;
        if (label.contains("sign in") || label.contains("login")) score -= 30;

        if (!e.isEnabled()) score -= 50;
        if (label.length() > 100) score -= 10;
        if (label.isBlank() && !"input".equals(tag) && !"textarea".equals(tag)) 
            score -= 20;

        return score;
    }

    private List<String> parseGoalIntoSteps(String goal) {
        List<String> steps = new ArrayList<>();
        String[] parts = goal.toLowerCase().split("(\\s*,\\s*|\\band\\b|\\bthen\\b)");
        for (String part : parts) {
            part = part.trim();
            if (!part.isEmpty() && part.length() > 2) steps.add(part);
        }
        if (steps.isEmpty()) steps.add(goal.toLowerCase());
        return steps;
    }

    private void updateGoals(String action, String value, String url) {
        if ("navigate".equals(action) && url != null && !url.isBlank()) {
            markGoalComplete("open");
            if (url.contains("youtube")) markGoalComplete("youtube");
        }
        if ("fill".equals(action) && value != null) {
            if (value.toLowerCase().contains("jab we met")) markGoalComplete("search");
        }
    }

    private void markGoalComplete(String keyword) {
        for (String goal : new ArrayList<>(remainingGoals)) {
            if (goal.contains(keyword.toLowerCase())) {
                remainingGoals.remove(goal);
                completedGoals.add(goal);
                System.out.println("✅ Goal completed: " + goal);
            }
        }
    }

    private String buildHistoryContext() {
        StringBuilder ctx = new StringBuilder();
        if (!completedGoals.isEmpty()) {
            ctx.append("✓ DONE: ").append(String.join(", ", completedGoals)).append("\n");
        }
        if (!remainingGoals.isEmpty()) {
            ctx.append("□ TODO: ").append(String.join(", ", remainingGoals)).append("\n");
        }
        if (lastThreeActions.size() >= 2) {
            String last = lastThreeActions.get(lastThreeActions.size() - 1);
            String prev = lastThreeActions.get(lastThreeActions.size() - 2);
            if (last.equals(prev)) {
                ctx.append("⚠️ WARNING: Last 2 actions were identical with no change. Choose DIFFERENT.\n");
            }
        }
        return ctx.toString();
    }

    private boolean isSearchContext(List<DomElement> elements, String uid) {
        return elements.stream()
            .filter(e -> uid != null && uid.equals(e.getUid()))
            .findFirst()
            .map(e -> {
                String r = e.getRole() != null ? e.getRole().toLowerCase() : "";
                String t = e.getType() != null ? e.getType().toLowerCase() : "";
                String p = e.getPlaceholder() != null ? e.getPlaceholder().toLowerCase() : "";
                return r.contains("search") || r.contains("searchbox") ||
                       t.equals("search") || p.contains("search");
            })
            .orElse(false);
    }

    private String labelOf(List<DomElement> elements, String uid) {
        return elements.stream()
            .filter(e -> uid != null && uid.equals(e.getUid()))
            .map(e -> {
                if (e.getText() != null && !e.getText().isBlank()) return e.getText();
                if (e.getAriaLabel() != null && !e.getAriaLabel().isBlank()) return e.getAriaLabel();
                if (e.getPlaceholder() != null && !e.getPlaceholder().isBlank()) return e.getPlaceholder();
                return uid;
            })
            .findFirst()
            .orElse(uid);
    }

    private void safeWait(Page page) {
        try {
            page.waitForLoadState(LoadState.NETWORKIDLE, 
                new Page.WaitForLoadStateOptions().setTimeout(4000));
        } catch (Exception e) {
            try {
                page.waitForLoadState(LoadState.DOMCONTENTLOADED, 
                    new Page.WaitForLoadStateOptions().setTimeout(5000));
            } catch (Exception ignored) {}
        }
        page.waitForTimeout(1000);
    }

    private int randomMs(int min, int max) {
        return ThreadLocalRandom.current().nextInt(min, max + 1);
    }

    private BrowserContext createStealthContext(Playwright playwright) {
        return playwright.chromium().launchPersistentContext(
            Paths.get(System.getProperty("user.home"), ".aether-browser-profile"),
            new BrowserType.LaunchPersistentContextOptions()
                .setHeadless(headless)
                .setChannel("msedge")
                .setArgs(List.of(
                    "--disable-blink-features=AutomationControlled",
                    "--disable-infobars",
                    "--no-default-browser-check",
                    "--no-first-run"
                ))
        );
    }

    private void applyStealthScripts(Page page) {
        page.addInitScript("""
            Object.defineProperty(navigator, 'webdriver', { get: () => undefined });
            Object.defineProperty(navigator, 'plugins', { get: () => [1, 2, 3, 4, 5] });
            Object.defineProperty(navigator, 'languages', { get: () => ['en-US', 'en'] });
            window.chrome = window.chrome || { runtime: {} };
            const origQuery = window.navigator.permissions.query;
            window.navigator.permissions.query = (params) => (
                params.name === 'notifications'
                    ? Promise.resolve({ state: Notification.permission })
                    : origQuery(params)
            );
        """);
    }
}