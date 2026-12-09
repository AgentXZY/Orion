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
                                LlmClient llmClient
) {
        this.snapshotEngine  = snapshotEngine;
        this.locatorResolver = locatorResolver;
        this.llmClient       = llmClient;
    }
    
    private boolean isFillable(String uid, List<DomElement> elements) {
        return elements.stream()
            .filter(e -> uid != null && uid.equals(e.getUid()))
            .findFirst()
            .map(e -> {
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
                        final boolean[] downloadComplete = {false};

            page.onDownload(download -> {
                try {
                    var dest = Paths.get(System.getProperty("user.home"),
                        "Downloads", download.suggestedFilename());
                    download.saveAs(dest);
                    System.out.println("📥 Downloaded: " + dest.toAbsolutePath());
                    downloadComplete[0] = true;
                } catch (Exception e) {
                    System.out.println("⚠️  Download save failed: " + e.getMessage());
                }
            });

            // Stuck detection state
            String lastUrl        = "";
            int    sameUrlCount   = 0;
            String lastClickedUid = "";
            int    sameClickCount = 0;

            for (int step = 1; step <= maxSteps; step++) {

                // Stop immediately if a file was downloaded
                if (downloadComplete[0]) {
                    System.out.println("🎯 Download complete — stopping after " + (step-1) + " steps.");
                    break;
                }

                String currentUrl = page.url();
                System.out.println("\n━━━ [STEP " + step + " | " + currentUrl + "] ━━━━━━━━━━━━━━━━━━━");
                System.out.println("📋 " + llmClient.getCurrentPlanStep());

                // ── Stuck detection ───────────────────────────────────────────
                if (currentUrl.equals(lastUrl)) {
                    sameUrlCount++;
                } else {
                    sameUrlCount   = 0;
                    sameClickCount = 0;
                    lastClickedUid = "";
                }
                lastUrl = currentUrl;

                // Only detect stuck on repeated identical clicks (not URL-based)
                // URL never changes on SPAs like start.spring.io so don't use sameUrlCount
                boolean isStuck = sameClickCount >= 3;
                if (isStuck) {
                    System.out.println("⚠️  Same element clicked 3x — advancing plan step.");
                    sameClickCount = 0;
                    lastClickedUid = "";
                    llmClient.advancePlanStep();
                }

                List<DomElement> elements;
                try {
                    elements = snapshotEngine.captureInteractiveElements(page, goal);
                } catch (Exception snapEx) {
                    if (downloadComplete[0]) { System.out.println("🎯 Download done — stopping."); break; }
                    System.out.println("⚠️  Snapshot failed, retrying...");
                    page.waitForTimeout(1500);
                    continue;
                }

                AgentAction action = llmClient.getNextAction(goal, currentUrl, elements, executionHistory);

                String act = action.getAction() == null ? "" : action.getAction().toLowerCase();
                System.out.println("🤖 [" + act.toUpperCase() + "] uid=" + action.getUid()
                    + " value=" + action.getValue());

                if ("complete".equals(act)) {
                    System.out.println("🎯 Task complete in " + step + " steps!");
                    break;
                }

                try {
                	if ("fill".equals(act) && !isFillable(action.getUid(), elements)) {
                	    String msg = "REJECTED: '" + resolveLabel(elements, action.getUid())
                	        + "' is not a text field; pick the input or click it first";
                	    System.out.println("🚫 " + msg);
                	    executionHistory.add(msg);
                	    continue;
                	}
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

                 // The first navigate is the bootstrap (URL from the planner), not a plan step
                    if (!(step == 1 && "navigate".equals(act))) {
                        llmClient.advancePlanStep();
                    }

                    // Track repeated clicks on same element
                if ("click".equals(act) && action.getUid() != null) {
                    if (action.getUid().equals(lastClickedUid)) {
                        sameClickCount++;
                    } else {
                        sameClickCount = 0;
                        lastClickedUid = action.getUid();
                    }
                }

                    page.waitForTimeout(ThreadLocalRandom.current().nextInt(900, 1600));

                } catch (Exception e) {
                	String msg = e.getMessage() == null ? "unknown error"
                		    : e.getMessage().replaceAll("\\s+", " ");
                		if (msg.length() > 220) msg = msg.substring(0, 220) + "...";
                    System.err.println("⚠️  Action failed: " + msg);
                    executionHistory.add("FAILED: " + act + " — " + msg);
                }
            }

            context.close();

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
                // Auto-press Enter only for search inputs
                if (isSearchInput(action.getUid(), elements)) {
                    page.waitForTimeout(200);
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