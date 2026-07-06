package com.web_auto.self_test.service;

import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.BrowserType;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import com.web_auto.self_test.model.AgentAction;
import com.web_auto.self_test.model.DomElement;

@Service
public class ExecutionLoopService {

    private final SnapshotEngine snapshotEngine;
    private final LocatorResolver locatorResolver;
    private final LlmClient llmClient;

    @Value("${aether.agent.max-steps:25}")
    private int maxSteps;

    @Value("${aether.agent.headless:false}")
    private boolean headless;

    public ExecutionLoopService(SnapshotEngine snapshotEngine,
                                LocatorResolver locatorResolver,
                                LlmClient llmClient) {
        this.snapshotEngine  = snapshotEngine;
        this.locatorResolver = locatorResolver;
        this.llmClient       = llmClient;
    }

    public void runAutomation(String goal) {
        System.out.println("🚀 Starting automation for goal: " + goal);

        // Reset planner state so each run starts fresh
        llmClient.resetPlan();

        List<String> executionHistory = new ArrayList<>();

        try (Playwright playwright = Playwright.create()) {

            BrowserContext context = playwright.chromium().launchPersistentContext(
                Paths.get(System.getProperty("user.home"), ".aether-browser-profile"),
                new BrowserType.LaunchPersistentContextOptions()
                    .setHeadless(headless)
                    .setChannel("msedge")
                    .setArgs(List.of(
                        "--disable-blink-features=AutomationControlled",
                        "--disable-infobars",
                        "--no-default-browser-check"
                    ))
            );

            Page page = context.newPage();
            applyStealthScripts(page);

            // Download handler — saves to ~/Downloads automatically
            page.onDownload(download -> {
                try {
                    var dest = Paths.get(System.getProperty("user.home"),
                        "Downloads", download.suggestedFilename());
                    download.saveAs(dest);
                    System.out.println("📥 Downloaded: " + dest.toAbsolutePath());
                } catch (Exception e) {
                    System.out.println("⚠️  Download save failed: " + e.getMessage());
                }
            });

            for (int step = 1; step <= maxSteps; step++) {

                String currentUrl = page.url();
                System.out.println("\n━━━ [STEP " + step + " | " + currentUrl + "] ━━━━━━━━━━━━━━━━━━━");
                System.out.println("📋 " + llmClient.getCurrentPlanStep());

                List<DomElement> elements = snapshotEngine.captureInteractiveElements(page, goal);

                AgentAction action = llmClient.getNextAction(
                    goal, currentUrl, elements, executionHistory);

                String act = action.getAction() == null ? "" : action.getAction().toLowerCase();
                System.out.println("🤖 [" + act.toUpperCase() + "] uid=" + action.getUid()
                    + " value=" + action.getValue());

                if ("complete".equals(act)) {
                    System.out.println("🎯 Task complete in " + step + " steps!");
                    break;
                }

                try {
                    executeAction(page, action, act, elements);

                    // Log with human-readable label, not raw UUID
                    String label = resolveLabel(elements, action.getUid());
                    String historyEntry = act + ": " + (
                        act.equals("navigate") ? action.getValue() :
                        act.equals("fill")     ? label + " = '" + action.getValue() + "'" :
                        act.equals("press")    ? action.getValue() :
                        label
                    );
                    executionHistory.add(historyEntry);
                    System.out.println("✅ " + historyEntry);

                    // Advance the plan step on success
                    llmClient.advancePlanStep();

                    page.waitForTimeout(ThreadLocalRandom.current().nextInt(900, 1600));

                } catch (Exception e) {
                    String msg = e.getMessage() != null
                        ? e.getMessage().split("\n")[0] : "unknown error";
                    System.err.println("⚠️  Action failed: " + msg);
                    executionHistory.add("FAILED: " + act + " — " + msg);
                }
            }

            try { context.close(); } catch (Exception ignored) {}
            System.out.println("✅ Browser session ended.");

        } catch (Exception e) {
            System.err.println("❌ Loop failed: " + e.getMessage());
            e.printStackTrace();
        }
    }

    // ── Action execution ─────────────────────────────────────────────────────

    private void executeAction(Page page, AgentAction action, String act,
                               List<DomElement> elements) {
        switch (act) {

            case "navigate" -> {
                System.out.println("🌐 Navigating to: " + action.getValue());
                page.navigate(action.getValue());
            }

            case "click" -> {
                Locator locator = getLocator(page, action.getUid());
                safeClick(page, locator, action.getUid());
            }

            case "fill" -> {
                Locator locator = getLocator(page, action.getUid());
                locator.scrollIntoViewIfNeeded();
                // Try standard fill first
                boolean filled = false;
                try {
                    typeHumanLike(locator, action.getValue());
                    filled = true;
                } catch (Exception e) {
                    System.out.println("⚠️  fill failed, trying click+type for custom dropdown...");
                }
                // Fallback for styled divs / custom dropdowns (IndiGo, Booking.com etc.)
                // Click to activate, then type character by character
                if (!filled) {
                    try {
                        locator.click();
                        page.waitForTimeout(300);
                        page.keyboard().type(action.getValue(),
                            new com.microsoft.playwright.Keyboard.TypeOptions().setDelay(80));
                        filled = true;
                    } catch (Exception e2) {
                        System.out.println("⚠️  click+type also failed: "
                            + e2.getMessage().split("\n")[0]);
                        throw e2;
                    }
                }
                // Auto-press Enter only for real search inputs
                if (filled && isSearchInput(action.getUid(), elements)) {
                    page.waitForTimeout(300);
                    locator.press("Enter");
                    System.out.println("↵  Enter pressed (search input)");
                }
            }

            case "press" -> {
                String key = action.getValue() != null ? action.getValue() : "Enter";
                if (action.getUid() != null && !action.getUid().isBlank()) {
                    getLocator(page, action.getUid()).press(key);
                } else {
                    page.keyboard().press(key);
                }
            }

            default -> System.out.println("⚠️  Unknown action: " + act);
        }
    }

    // ── Click with 3 fallbacks ───────────────────────────────────────────────

    private void safeClick(Page page, Locator locator, String uid) {
        // Try 1: scroll → wait → hover → click
        try {
            locator.scrollIntoViewIfNeeded();
            page.waitForTimeout(ThreadLocalRandom.current().nextInt(80, 200));
            locator.hover();
            page.waitForTimeout(ThreadLocalRandom.current().nextInt(80, 250));
            locator.click();
            return;
        } catch (Exception e) {
            System.out.println("⚠️  Normal click failed: " + e.getMessage().split("\n")[0]);
        }

        // Try 2: force click (skips viewport/stability checks)
        try {
            System.out.println("🔄 Force click...");
            locator.click(new Locator.ClickOptions().setForce(true));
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

    private void applyStealthScripts(Page page) {
        page.addInitScript("""
            Object.defineProperty(navigator, 'webdriver', { get: () => undefined });
            Object.defineProperty(navigator, 'plugins',   { get: () => [1,2,3,4,5] });
            Object.defineProperty(navigator, 'languages', { get: () => ['en-US','en'] });
            window.chrome = window.chrome || { runtime: {} };
        """);
    }
}