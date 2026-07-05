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

	@Value("${aether.agent.max-steps}")
	private int maxSteps;

	@Value("${aether.agent.headless}")
	private boolean headless;

	public ExecutionLoopService(SnapshotEngine snapshotEngine, LocatorResolver locatorResolver, LlmClient llmClient) {
		super();
		this.snapshotEngine = snapshotEngine;
		this.locatorResolver = locatorResolver;
		this.llmClient = llmClient;
	}

	public void runAutomation(String goal) {
		System.out.println("🚀 Starting automation loop for goal: " + goal);
		List<String> executionHistory = new ArrayList<>();

		try (Playwright playwright = Playwright.create()) {
			// ── STEALTH DEFENSE: Launching Edge with automation overrides ──
			BrowserContext context = playwright.chromium().launchPersistentContext(
					Paths.get(System.getProperty("user.home"), ".aether-browser-profile"),
					new BrowserType.LaunchPersistentContextOptions().setHeadless(headless).setChannel("msedge")
							.setArgs(List.of("--disable-blink-features=AutomationControlled", "--disable-infobars",
									"--no-default-browser-check")));

			Page page = context.newPage();
			// Apply JS fingerprints masking before navigating anywhere
			applyStealthScripts(page);

			for (int step = 1; step <= maxSteps; step++) {
				String currentUrl = page.url();
				System.out.println("\n━━━ [STEP " + step + " | " + currentUrl + "] ━━━━━━━━━━━━━━━━━━━");

				// 1. Snapshot layout extraction
				List<DomElement> elements = snapshotEngine.captureInteractiveElements(page,goal);

				// 2. Query LLM Client with current history context
				AgentAction nextAction = llmClient.getNextAction(goal, currentUrl, elements, executionHistory);

				String actionType = nextAction.getAction() == null ? "" : nextAction.getAction().toLowerCase();
				System.out.println(
						"🤖 LLM Choice: [" + actionType.toUpperCase() + "] | Target UID: " + nextAction.getUid());

				// 3. INTEL_EXIT: Early termination gate handled by LLM evaluation
				if ("complete".equals(actionType)) {
					System.out.println("🎯 SMART EXIT: The AI verified that the task was successfully completed in "
							+ step + " steps!");
					break;
				}

				// 4. Action execution router engine
				try {
					executeAction(page, nextAction, actionType);

					// Log current tracking history step to keep LLM aware of previous actions
					executionHistory.add(actionType + " (UID: " + nextAction.getUid() + ")");

					// Variable dynamic network cooling delay
					page.waitForTimeout(ThreadLocalRandom.current().nextInt(1000, 1800));

				} catch (Exception e) {
				    String failReason = e.getMessage();
				    System.err.println("⚠️ Step execution failed: " + failReason);
				    executionHistory.add("FAILED: " + actionType + " (" + nextAction.getUid() + ") — " + failReason);
				}
			}

			context.close();
		} catch (Exception e) {
			System.err.println("❌ Core execution loop failure: " + e.getMessage());
		}
	}

	// ── DECIDING THE ACITON ──────────────────────────────────────────────
	
	private void executeAction(Page page, AgentAction action, String act) {
	    switch (act) {
	    case "navigate" -> {
	        System.out.println("🌐 Anti-Bot Navigation to: " + action.getValue());
	        page.navigate(action.getValue());
	    }
	    case "click" -> {
	        Locator locator = validateAndGetLocator(page, action.getUid());
	        locator.hover();
	        page.waitForTimeout(ThreadLocalRandom.current().nextInt(100, 300));
	        locator.click();
	    }
	    case "fill" -> {
	        Locator locator = validateAndGetLocator(page, action.getUid());
	        typeHumanLike(locator, action.getValue());
	        locator.press("Enter");
	    }
	    case "press" -> {
	        if (action.getUid() != null && !action.getUid().isBlank()) {
	            Locator locator = validateAndGetLocator(page, action.getUid());
	            locator.press(action.getValue());
	        } else {
	            page.keyboard().press(action.getValue());
	        }
	    }
	    default -> System.out.println("⚠️ Action rule unrecognized: " + act);
	    }
	}
	
	// ── NEW VALIDATION METHOD ──────────────────────────────────────────────

	private Locator validateAndGetLocator(Page page, String uid) {
	    if (uid == null || uid.isBlank()) {
	        throw new IllegalArgumentException("UID is null or blank");
	    }
	    
	    Locator locator = locatorResolver.resolve(page, uid);
	    
	    // Check if element exists at all
	    int count = locator.count();
	    if (count == 0) {
	        throw new RuntimeException("Element " + uid + " not found on page (stale or removed)");
	    }
	    
	    // Check if visible and stable (not hidden, not animating)
	    if (!locator.isVisible()) {
	        throw new RuntimeException("Element " + uid + " exists but is not visible");
	    }
	    
	    // Check if enabled
	    if (!locator.isEnabled()) {
	        throw new RuntimeException("Element " + uid + " exists but is disabled");
	    }
	    return locator;
	}
	
	// ── STEALTH HELPER METHODS ──────────────────────────────────────────────

    private void applyStealthScripts(Page page) {
        page.addInitScript("""
            Object.defineProperty(navigator, 'webdriver', { get: () => undefined });
            Object.defineProperty(navigator, 'plugins', { get: () => [1, 2, 3, 4, 5] });
            Object.defineProperty(navigator, 'languages', { get: () => ['en-US', 'en'] });
            window.chrome = window.chrome || { runtime: {} };
        """);
    }
    
    private void typeHumanLike(Locator locator, String value) {
        locator.click();
        locator.fill(""); // Flush prior values securely
        
        // Simulates natural uneven keyboard cadence speeds
        int minDelay = 40;
        int maxDelay = 110;
        int randomDelay = ThreadLocalRandom.current().nextInt(minDelay, maxDelay + 1);
        
        locator.pressSequentially(value, new Locator.PressSequentiallyOptions().setDelay(randomDelay));
    }

}
