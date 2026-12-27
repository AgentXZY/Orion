package com.web_auto.self_test.service;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import com.web_auto.orion.service.ExecutionLoopService;

/** Pure unit tests for verification and recovery decisions. */
class ExecutionLoopServiceTest {

	@Test
	void clickIsEffectiveOnlyWhenPageChanges() {
		assertTrue(ExecutionLoopService.isEffective("click", true, "", false));
		assertFalse(ExecutionLoopService.isEffective("click", false, "", false));
	}

	@Test
	void fillIsEffectiveOnlyWhenValueVerified() {
		assertTrue(ExecutionLoopService.isEffective("fill", false, "", true));
		assertFalse(ExecutionLoopService.isEffective("fill", true, "field shows '' instead of 'x'", true));
		assertTrue(ExecutionLoopService.isEffective("click", false, "", true)); // focusing a field
	}

	@Test
	void navigateAndPressAreEffectiveIfTheyDidNotThrow() {
		assertTrue(ExecutionLoopService.isEffective("navigate", false, "", false));
		assertTrue(ExecutionLoopService.isEffective("press", false, "", false));
	}

	@Test
	void fieldMatchToleratesAutocompleteAndWhitespace() {
		assertTrue(ExecutionLoopService.fieldMatches("Delhi (DEL)", "delhi"));
		assertTrue(ExecutionLoopService.fieldMatches("  think and  grow rich ", "Think and grow rich"));
		assertFalse(ExecutionLoopService.fieldMatches("Spring Web", "Lombok"));
		assertFalse(ExecutionLoopService.fieldMatches(null, "x"));
	}

	@Test
	void replanTriggers() {
		assertNull(ExecutionLoopService.replanReason(null, 0, 3, 0, "OK"));
		assertNull(ExecutionLoopService.replanReason(null, 2, 3, 1, "OK"));
		assertNotNull(ExecutionLoopService.replanReason(null, 3, 3, 0, "FAILED"));
		assertNotNull(ExecutionLoopService.replanReason(null, 0, 3, 2, "OK"));
		assertTrue(ExecutionLoopService.replanReason("Executor blocked", 0, 3, 0, "OK").contains("blocked"));
	}

	@Test
	void repeatedFillIsDetectedOnlyForSameFieldAndText() {
		String last = ExecutionLoopService.actionKey("fill", "uid-1", "Spring Web");
		assertTrue(ExecutionLoopService.isRepeatedFill(last, "fill", "uid-1", " spring web "));
		assertFalse(ExecutionLoopService.isRepeatedFill(last, "fill", "uid-1", "Lombok"));
		assertFalse(ExecutionLoopService.isRepeatedFill(last, "fill", "uid-2", "Spring Web"));
		assertFalse(ExecutionLoopService.isRepeatedFill(last, "click", "uid-1", "Spring Web"));
		String afterClick = ExecutionLoopService.actionKey("click", "uid-9", "");
		assertFalse(ExecutionLoopService.isRepeatedFill(afterClick, "fill", "uid-1", "Spring Web"));
	}

	@Test
	void suggestionHintTellsExecutorToPick() {
		String hint = ExecutionLoopService.suggestionHint(java.util.List.of("Spring Web", "Spring Web Services"));
		assertTrue(hint.contains("Spring Web | Spring Web Services"));
		assertTrue(hint.contains("click the matching suggestion"));
		assertTrue(ExecutionLoopService.suggestionHint(java.util.List.of()).contains("No suggestion"));
	}

	@Test
	void sensitiveLabelsNeedConfirmation() {
		for (String s : java.util.List.of("Pay Now", "Place your order", "Proceed to Payment", "Book Now",
				"Confirm Booking", "Buy Now", "Complete purchase", "Proceed to checkout"))
			assertTrue(ExecutionLoopService.isSensitiveLabel(s), s);
		for (String s : java.util.List.of("Search Flight", "Add to Cart", "Facebook", "Paypal info",
				"Booking details", "7 (January 2027)", "Generate"))
			assertFalse(ExecutionLoopService.isSensitiveLabel(s), s);
	}

	@Test
	void visionElementsAreRecognisedByUidPrefixOrSource() {
		var byUid = new com.web_auto.orion.model.DomElement();
		byUid.setUid("vision-123");
		assertTrue(ExecutionLoopService.isVisionElement(byUid));

		var bySource = new com.web_auto.orion.model.DomElement();
		bySource.setUid("abc");
		bySource.setSource("mirage");
		assertTrue(ExecutionLoopService.isVisionElement(bySource));

		var dom = new com.web_auto.orion.model.DomElement();
		dom.setUid("abc");
		assertFalse(ExecutionLoopService.isVisionElement(dom)); // source defaults to "dom"
		assertFalse(ExecutionLoopService.isVisionElement(null));
	}

	@Test
	void planAdvancesOnFinalOrOnNavigationAfterClickOrAutoSubmitFill() {
		// executor said final
		assertTrue(ExecutionLoopService.shouldAdvanceStep("click", "final", false, false));
		assertTrue(ExecutionLoopService.shouldAdvanceStep("fill", "final", false, false));
		// in_progress, but the page navigated → step evidently done
		assertTrue(ExecutionLoopService.shouldAdvanceStep("click", "in_progress", false, true));
		assertTrue(ExecutionLoopService.shouldAdvanceStep("fill", "in_progress", true, true));
		// in_progress without navigation, or a non-submitting fill → stay on the step
		assertFalse(ExecutionLoopService.shouldAdvanceStep("click", "in_progress", false, false));
		assertFalse(ExecutionLoopService.shouldAdvanceStep("fill", "in_progress", false, true));
		assertFalse(ExecutionLoopService.shouldAdvanceStep("fill", "in_progress", true, false));
		assertFalse(ExecutionLoopService.shouldAdvanceStep("press", "in_progress", false, true));
		// scroll never finishes a step
		assertFalse(ExecutionLoopService.shouldAdvanceStep("scroll", "final", false, true));
	}

	@Test
	void successfulClickResetsRepeatedClickGuard() {
		// two ineffective repeats of the same click: guard is armed (3rd identical click → replan)
		int count = ExecutionLoopService.sameClickCountAfter("click", "uid-1", false, "", 0); // first click
		assertTrue(count == 0);
		count = ExecutionLoopService.sameClickCountAfter("click", "uid-1", false, "uid-1", count);
		count = ExecutionLoopService.sameClickCountAfter("click", "uid-1", false, "uid-1", count);
		assertTrue(count == 2);
		assertNotNull(ExecutionLoopService.replanReason(null, 0, 3, count, "INEFFECTIVE"));

		// the 3rd attempt succeeds: guard resets, so the next step does not replan
		count = ExecutionLoopService.sameClickCountAfter("click", "uid-1", true, "uid-1", 1);
		assertTrue(count == 0);
		assertNull(ExecutionLoopService.replanReason(null, 0, 3, count, "OK"));

		// any effective action resets it; non-click ineffective actions leave it unchanged
		assertTrue(ExecutionLoopService.sameClickCountAfter("fill", "uid-2", true, "uid-1", 1) == 0);
		assertTrue(ExecutionLoopService.sameClickCountAfter("fill", "uid-2", false, "uid-1", 1) == 1);
		// a different element restarts the count
		assertTrue(ExecutionLoopService.sameClickCountAfter("click", "uid-3", false, "uid-1", 1) == 0);
	}

	@Test
	void safetyGateCatchesIrreversibleActionsCaseInsensitively() {
		for (String s : java.util.List.of("PAY NOW", "Complete Purchase", "place order", "Confirm booking",
				"Delete account", "Delete my account", "Permanently delete", "permanently  delete project",
				"Transfer funds", "TRANSFER THE FUNDS"))
			assertTrue(ExecutionLoopService.isSensitiveLabel(s), s);
		for (String s : java.util.List.of("Account settings", "Delete draft", "Funds overview", "Transfer history",
				"Search", "Add Web"))
			assertFalse(ExecutionLoopService.isSensitiveLabel(s), s);
	}

	@Test
	void safetyGateInspectsTextAriaLabelAndPlaceholder() {
		var iconButton = new com.web_auto.orion.model.DomElement();
		iconButton.setText("→");
		iconButton.setAriaLabel("Transfer funds");
		assertTrue(ExecutionLoopService.isSensitiveLabel(ExecutionLoopService.safetyGateLabel(iconButton)));

		var harmless = new com.web_auto.orion.model.DomElement();
		harmless.setText("Next");
		assertFalse(ExecutionLoopService.isSensitiveLabel(ExecutionLoopService.safetyGateLabel(harmless)));
		assertTrue(ExecutionLoopService.safetyGateLabel(null).isEmpty());
	}

	@Test
	void terminalActionsAreDetectedForPreflight() {
		for (String s : java.util.List.of("GENERATE", "Generate project", "Submit", "Proceed to Checkout",
				"Place order", "Confirm booking", "Book now", "Search Flights", "Download", "Download TLauncher"))
			assertTrue(ExecutionLoopService.isTerminalAction(s), s);
		for (String s : java.util.List.of("Search", "Add dependencies", "Spring Web", "Flights", "Explore", ""))
			assertFalse(ExecutionLoopService.isTerminalAction(s), s);
		assertFalse(ExecutionLoopService.isTerminalAction(null));
	}

	@Test
	void terminalMatcherCatchesConcatenatedLabels() {
		// start.spring.io renders the shortcut hint glued to the button text
		assertTrue(ExecutionLoopService.isTerminalAction("GENERATECTRL + ⏎"));
		assertTrue(ExecutionLoopService.isTerminalAction("SubmitOrder"));
		assertTrue(ExecutionLoopService.isTerminalAction("checkoutNow"));
		assertTrue(ExecutionLoopService.isTerminalAction("Book\n  now"));
		assertTrue(ExecutionLoopService.isTerminalAction("DOWNLOADZIP"));
	}

	@Test
	void preflightBlocksAtMostMaxRetriesThenProceeds() {
		assertTrue(ExecutionLoopService.preflightDecision(true, 0, 2) == ExecutionLoopService.PreflightDecision.PROCEED);
		assertTrue(ExecutionLoopService.preflightDecision(false, 0, 2) == ExecutionLoopService.PreflightDecision.BLOCK);
		assertTrue(ExecutionLoopService.preflightDecision(false, 1, 2) == ExecutionLoopService.PreflightDecision.BLOCK);
		// cap reached: never a third block, so the gate can't loop
		assertTrue(ExecutionLoopService.preflightDecision(false, 2, 2)
				== ExecutionLoopService.PreflightDecision.PROCEED_AFTER_CAP);
		assertTrue(ExecutionLoopService.preflightDecision(false, 5, 2)
				== ExecutionLoopService.PreflightDecision.PROCEED_AFTER_CAP);
		assertTrue(ExecutionLoopService.preflightDecision(true, 2, 2) == ExecutionLoopService.PreflightDecision.PROCEED);
	}

	@Test
	void scrollThatDidNotMoveIsIneffective() {
		assertFalse(ExecutionLoopService.isEffective("scroll", false, "the page did not move", false));
		assertTrue(ExecutionLoopService.isEffective("scroll", false, "", false));
	}

	@Test
	void clickAttemptsAreBoundedWellBelowPlaywrightDefault() {
		// pre-scroll + scroll + hover + click + force click must not approach the 30s Playwright default
		double worstCase = 4 * ExecutionLoopService.CLICK_TIMEOUT_MS + ExecutionLoopService.FORCE_CLICK_TIMEOUT_MS;
		assertTrue(worstCase <= 15000, "click budget too large: " + worstCase);
	}

	@Test
	void hudBadgeComesFromPlanStep() {
		assertTrue(ExecutionLoopService.hudBadge("Step 2/9: Add Spring Web").equals("Step 2/9"));
		assertTrue(ExecutionLoopService.hudBadge("Plan complete — awaiting verification of the goal").equals("Done"));
		assertTrue(ExecutionLoopService.hudBadge("No plan").isEmpty());
		assertTrue(ExecutionLoopService.hudBadge(null).isEmpty());
	}

	@Test
	void hudActionTextIsShortAndHumanReadable() {
		assertTrue(ExecutionLoopService.hudActionText("fill", "Group", "vinam.test", "Step 3/9: Set Group")
			.equals("Filling Group → vinam.test"));
		assertTrue(ExecutionLoopService.hudActionText("click", "Spring Web | Build web apps", "",
			"Step 5/9: Add Spring Web dependency").equals("Adding Spring Web…"));
		assertTrue(ExecutionLoopService.hudActionText("scroll", "", "down", "Step 1/2: x").equals("Scrolling down…"));
		assertTrue(ExecutionLoopService.hudActionText("click", "Generate", "", "Step 9/9: Click Generate")
			.equals("Clicking Generate…"));
		assertTrue(ExecutionLoopService.hudActionText("fill", "x".repeat(80), "y", "").length() < 60);
	}

	@Test
	void secondClickOnAddedModalItemIsBlockedAsDoubleToggle() {
		var row = new com.web_auto.orion.model.DomElement();
		row.setTag("div");
		row.setText("Spring Web | Build web, including RESTful applications");
		row.setInPopup(true);
		assertTrue(ExecutionLoopService.isToggleLike(row));

		String page = ExecutionLoopService.pageKey("https://start.spring.io/#!type=maven-project");
		java.util.Set<String> toggled = new java.util.HashSet<>();
		// first click: nothing recorded yet -> allowed
		assertFalse(ExecutionLoopService.isDoubleToggle(toggled, page, "Spring Web", false, true, false));

		// Step 8 added it; Steps 10-11 reopen the modal and click it again while the form lists it
		toggled.add(ExecutionLoopService.toggleKey(page, "Spring Web"));
		assertTrue(ExecutionLoopService.isDoubleToggle(toggled, page, "spring  web", false, true, true));
		// a checkbox-like target marked selected counts too
		assertTrue(ExecutionLoopService.isDoubleToggle(toggled, page, "Spring Web", true, false, false));

		// removed meanwhile (no longer listed outside the modal) -> re-adding is allowed
		assertFalse(ExecutionLoopService.isDoubleToggle(toggled, page, "Spring Web", false, true, false));
		// another page / another item -> allowed
		assertFalse(ExecutionLoopService.isDoubleToggle(toggled, "https://other.site/", "Spring Web", false, true, true));
		assertFalse(ExecutionLoopService.isDoubleToggle(toggled, page, "Lombok", false, true, true));
	}

	@Test
	void plainButtonsAreNotToggleLike() {
		var button = new com.web_auto.orion.model.DomElement();
		button.setTag("button");
		button.setText("ADD DEPENDENCIES");
		assertFalse(ExecutionLoopService.isToggleLike(button));
		assertFalse(ExecutionLoopService.isToggleLike(null));
	}

	@Test
	void popupTriggersSkipPreflightButRealTerminalButtonsDoNot() {
		String page = "https://tlauncher.org/";
		var downloadTl = new com.web_auto.orion.model.DomElement();
		downloadTl.setTag("a");
		downloadTl.setText("DOWNLOAD TL");
		downloadTl.setHref("https://tlauncher.org/#dPopup"); // snapshot stores the resolved href
		assertTrue(ExecutionLoopService.isTerminalAction(ExecutionLoopService.safetyGateLabel(downloadTl)));
		assertTrue(ExecutionLoopService.opensPopupInstead(downloadTl, page));
		assertTrue(ExecutionLoopService.opensPopupInstead(downloadTl, "https://tlauncher.org/#top"));

		var trigger = new com.web_auto.orion.model.DomElement();
		trigger.setTag("button");
		trigger.setText("DOWNLOAD TL");
		trigger.setOpensPopup(true); // aria-haspopup / data-bs-toggle / raw href="#dPopup"
		assertTrue(ExecutionLoopService.opensPopupInstead(trigger, page));

		var generate = new com.web_auto.orion.model.DomElement();
		generate.setTag("button");
		generate.setText("GENERATECTRL + ⏎");
		assertTrue(ExecutionLoopService.isTerminalAction(ExecutionLoopService.safetyGateLabel(generate)));
		assertFalse(ExecutionLoopService.opensPopupInstead(generate, "https://start.spring.io/"));

		// the real download inside the opened popup still gets the pre-flight check
		var macDownload = new com.web_auto.orion.model.DomElement();
		macDownload.setTag("a");
		macDownload.setText("Download for macOS");
		macDownload.setInPopup(true);
		macDownload.setHref("https://tlauncher.org/download/mac");
		assertFalse(ExecutionLoopService.opensPopupInstead(macDownload, page));
		// links to another page's fragment and bare "#" are not popup triggers
		macDownload.setHref("https://tlauncher.org/other#x");
		assertFalse(ExecutionLoopService.opensPopupInstead(macDownload, page));
		macDownload.setHref("https://tlauncher.org/#");
		assertFalse(ExecutionLoopService.opensPopupInstead(macDownload, page));
	}

	// ── Pre-flight cross-check: start.spring.io false positives ──

	private static final String SPRING_GOAL = "On start.spring.io create a Maven project in Java with Spring Boot 4.0.11,"
		+ " group vinam.test, artifact demo, and add the Spring Web and Lombok dependencies, then generate it";

	/** Live DOM evidence of a correctly configured page (Java 25 is the site default). */
	private static final java.util.List<String> SPRING_OK_EVIDENCE = java.util.List.of(
		"Project = Maven", "Language = Java", "Spring Boot = 4.0.11", "Packaging = Jar",
		"Configuration = Properties", "Java = 25",
		"Group = vinam.test", "Artifact = demo", "Package name = vinam.test.demo",
		"spring web", "lombok");

	@Test
	void preflightFalsePositiveWrongBootVersionIsDropped() {
		var still = ExecutionLoopService.unresolvedPreflightMissing(SPRING_GOAL,
			java.util.List.of("Spring Boot version is 4.2.2 instead of 4.0.11"), SPRING_OK_EVIDENCE);
		assertTrue(still.isEmpty(), still.toString());
		// phrased without the requested value: the goal's value after "Boot" is checked instead
		assertTrue(ExecutionLoopService.unresolvedPreflightMissing(SPRING_GOAL,
			java.util.List.of("Spring Boot 4.2.2 is selected"), SPRING_OK_EVIDENCE).isEmpty());
	}

	@Test
	void preflightFalsePositiveAddedDependenciesAreDropped() {
		var still = ExecutionLoopService.unresolvedPreflightMissing(SPRING_GOAL,
			java.util.List.of("Spring Web dependency", "Lombok", "Spring Web and Lombok dependencies not added"),
			SPRING_OK_EVIDENCE);
		assertTrue(still.isEmpty(), still.toString());
	}

	@Test
	void preflightUnrequestedJavaDefaultIsDropped() {
		var still = ExecutionLoopService.unresolvedPreflightMissing(SPRING_GOAL,
			java.util.List.of("Java 25 selected", "Java version 25"), SPRING_OK_EVIDENCE);
		assertTrue(still.isEmpty(), still.toString());
	}

	@Test
	void preflightGenuinelyMissingRequestedSettingsStillBlock() {
		java.util.List<String> wrongPage = java.util.List.of(
			"Project = Maven", "Language = Java", "Spring Boot = 4.2.2", "Java = 25",
			"Group = vinam.test", "spring web"); // wrong version, Lombok not added
		var missing = java.util.List.of("Spring Boot 4.0.11 not selected", "Lombok dependency");
		var still = ExecutionLoopService.unresolvedPreflightMissing(SPRING_GOAL, missing, wrongPage);
		assertTrue(still.equals(missing), still.toString());
		// still blocks through the unchanged gate (2-block cap preserved)
		assertTrue(ExecutionLoopService.preflightDecision(still.isEmpty(), 0, 2)
			== ExecutionLoopService.PreflightDecision.BLOCK);
		assertTrue(ExecutionLoopService.preflightDecision(still.isEmpty(), 2, 2)
			== ExecutionLoopService.PreflightDecision.PROCEED_AFTER_CAP);

		// an explicitly requested Java version that is not selected is NOT treated as a default
		String java17Goal = "Spring Boot 4.0.11 project with Java 17 and Spring Web";
		assertTrue(ExecutionLoopService.unresolvedPreflightMissing(java17Goal,
			java.util.List.of("Java 25 is selected"), SPRING_OK_EVIDENCE).size() == 1);
		assertTrue(ExecutionLoopService.unresolvedPreflightMissing(java17Goal,
			java.util.List.of("Java 17"), SPRING_OK_EVIDENCE).size() == 1);
		// wrong group still blocks
		assertTrue(ExecutionLoopService.unresolvedPreflightMissing(SPRING_GOAL,
			java.util.List.of("Group is com.example instead of vinam.test"),
			java.util.List.of("Group = com.example")).size() == 1);
	}

	@Test
	void preflightCrossCheckUsesExactNotSubstringMatching() {
		// 4.0.1 is not 4.0.11
		assertTrue(ExecutionLoopService.unresolvedPreflightMissing(SPRING_GOAL,
			java.util.List.of("Spring Boot 4.0.11"), java.util.List.of("Spring Boot = 4.0.1")).size() == 1);
		// "Spring Web Services" does not confirm "Spring Web"
		assertTrue(ExecutionLoopService.unresolvedPreflightMissing(SPRING_GOAL,
			java.util.List.of("Spring Web dependency"), java.util.List.of("spring web services")).size() == 1);
		// no evidence -> nothing is dropped except unrequested values
		assertTrue(ExecutionLoopService.unresolvedPreflightMissing(SPRING_GOAL,
			java.util.List.of("Spring Web", "Lombok"), java.util.List.of()).size() == 2);
		// unparseable or empty items are kept, not silently dropped
		assertTrue(ExecutionLoopService.unresolvedPreflightMissing(SPRING_GOAL,
			java.util.List.of("???"), SPRING_OK_EVIDENCE).size() == 1);
	}

	@Test
	void toggledTitlesAreScopedToThePage() {
		var toggled = new java.util.HashSet<String>();
		toggled.add(ExecutionLoopService.toggleKey("https://start.spring.io/", "Spring Web"));
		toggled.add(ExecutionLoopService.toggleKey("https://other.site/", "Lombok"));
		assertTrue(ExecutionLoopService.toggledTitles(toggled, "https://start.spring.io/")
			.equals(java.util.List.of("spring web")));
	}
}
