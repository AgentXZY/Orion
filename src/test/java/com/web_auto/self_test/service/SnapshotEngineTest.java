package com.web_auto.self_test.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.util.List;

import org.junit.jupiter.api.Test;

import com.web_auto.orion.model.DomElement;
import com.web_auto.orion.service.EmbeddingClient;
import com.web_auto.orion.service.LlmClient;
import com.web_auto.orion.service.SnapshotEngine;
import com.web_auto.orion.service.VisionClient;

/** Pure unit tests for snapshot ranking (no browser, no network). */
class SnapshotEngineTest {

	@Test
	void popupItemsSurviveRankingAndComeFirst() {
		DomElement nav = element("nav", false);
		DomElement other = element("other", false);
		DomElement option = element("Spring Web", true);
		List<DomElement> all = List.of(nav, other, option);

		// embedding ranked the popup option last and the limit would cut it
		List<DomElement> out = SnapshotEngine.popupFirst(all, List.of(0, 1, 2), 2);
		assertEquals(List.of(option, nav), out);
	}

	@Test
	void displayScoreOrdersPopupThenVisibleThenOffscreen() {
		DomElement popupItem = element("li", true);
		popupItem.setTag("li");
		DomElement visibleInput = element("Group", false);
		visibleInput.setTag("input");
		DomElement offscreenButton = element("4.0.10", false);
		offscreenButton.setTag("button");
		offscreenButton.setOffscreen(true);
		assertEquals(true, LlmClient.displayScore(popupItem) > LlmClient.displayScore(visibleInput));
		assertEquals(true, LlmClient.displayScore(visibleInput) > LlmClient.displayScore(offscreenButton));
	}

	@Test
	void visionElementsNearDomElementsAreDroppedAsDuplicates() {
		DomElement dom = centered(element("Search", false), 100, 100);
		DomElement noCenter = element("hidden", false); // DOM element without a center is ignored
		DomElement nearby = centered(element("Search icon", false), 110, 115); // ~18px away
		nearby.setSource("mirage");
		DomElement far = centered(element("Canvas button", false), 400, 300);
		far.setSource("mirage");

		List<DomElement> merged = SnapshotEngine.mergeVisionElements(
				List.of(dom, noCenter), List.of(nearby, far), SnapshotEngine.VISION_DEDUP_PX);
		assertEquals(List.of(dom, noCenter, far), merged);
	}

	@Test
	void popupSearchInputIsNeverEvictedByManyPopupRows() throws Exception {
		// start.spring.io-like modal: 35 dependency rows ranked above the modal's search input
		List<DomElement> all = new java.util.ArrayList<>();
		for (int i = 0; i < 35; i++) {
			DomElement row = element("Dependency " + i, true);
			row.setTag("li");
			all.add(row);
		}
		for (int i = 0; i < 10; i++) all.add(element("page link " + i, false));
		DomElement search = element("Search dependencies", true);
		search.setTag("input");
		search.setType("text");
		all.add(search); // ranked last by the embedding

		List<Integer> ranked = new java.util.ArrayList<>();
		for (int i = 0; i < all.size(); i++) ranked.add(i);

		List<DomElement> out = SnapshotEngine.popupFirst(all, ranked, 50);
		assertSame(search, out.get(0));                                  // reserved top slot
		assertEquals(all.size(), out.size()); // 46 < limit: everything kept, nothing duplicated
		assertEquals(true, out.subList(0, 25).stream().allMatch(DomElement::isInPopup)); // popup block first
		assertEquals(1, out.stream().filter(e -> e == search).count());  // not duplicated

		// and it survives the executor's 40-element cap as E1
		LlmClient client = new LlmClient();
		var list = new com.fasterxml.jackson.databind.ObjectMapper()
				.readTree(client.buildElementList(out, List.of()));
		assertEquals("Search dependencies", list.get(0).path("label").asText());
	}

	@Test
	void popupCheckboxesAndRowsDoNotClaimReservedSlots() {
		DomElement checkbox = element("Include beta", true);
		checkbox.setTag("input");
		checkbox.setType("checkbox");
		DomElement combo = element("Version", true);
		combo.setTag("div");
		combo.setRole("combobox");
		DomElement row = element("Option A", true);
		row.setTag("li");

		List<DomElement> out = SnapshotEngine.popupFirst(List.of(checkbox, row, combo), List.of(0, 1, 2), 10);
		assertEquals(List.of(combo, checkbox, row), out); // only the combobox is reserved
		assertEquals(false, SnapshotEngine.isFormControl(checkbox));
		assertEquals(true, SnapshotEngine.isFormControl(combo));
	}

	@Test
	void visionRunsOnlyForSparseDomOrWhenForced() {
		assertEquals(true, SnapshotEngine.shouldRunVision(14, 15));
		assertEquals(false, SnapshotEngine.shouldRunVision(15, 15));
		assertEquals(false, SnapshotEngine.shouldRunVision(120, 15));
		assertEquals(true, SnapshotEngine.shouldRunVision(120, 0));  // forced
		assertEquals(true, SnapshotEngine.shouldRunVision(120, -1)); // forced
	}

	@Test
	void passwordAndCardFieldsAreRedacted() {
		DomElement password = element("hunter2", false); // label fell back to the value
		password.setTag("input");
		password.setType("password");
		password.setValue("hunter2");
		SnapshotEngine.redactSensitive(password);
		assertEquals("[REDACTED]", password.getValue());
		assertEquals("[REDACTED]", password.getText());

		DomElement card = element("Card number", false); // real label is kept
		card.setTag("input");
		card.setType("text");
		card.setAutocomplete("cc-number");
		card.setValue("4111 1111 1111 1111");
		SnapshotEngine.redactSensitive(card);
		assertEquals("[REDACTED]", card.getValue());
		assertEquals("Card number", card.getText());

		DomElement newPassword = element("New password", false);
		newPassword.setAutocomplete("section-x NEW-PASSWORD");
		assertEquals(true, SnapshotEngine.isSensitiveInput(newPassword));

		DomElement search = element("Search", false);
		search.setTag("input");
		search.setType("search");
		search.setValue("spring web");
		SnapshotEngine.redactSensitive(search);
		assertEquals("spring web", search.getValue()); // ordinary fields untouched
	}

	@Test
	void embeddingRankingIsReusedOnlyWhenPageAndStepAreUnchanged() {
		int[] calls = { 0 };
		EmbeddingClient fake = new EmbeddingClient() {
			@Override
			public List<Integer> rankBySimilarity(String query, List<String> texts, int topK) {
				calls[0]++;
				List<Integer> idx = new java.util.ArrayList<>();
				for (int i = 0; i < texts.size(); i++) idx.add(i);
				return idx;
			}
		};
		SnapshotEngine engine = new SnapshotEngine(fake, new VisionClient());
		engine.embeddingSkipMax = 0; // exercise the cache, not the small-list skip
		java.util.function.Supplier<List<DomElement>> page = () -> List.of(
				centered(element("Search", false), 10, 10), centered(element("Login", false), 50, 10));

		var m1 = new com.web_auto.orion.model.RunMetrics().startStep(1);
		List<DomElement> first = engine.rankWithCache(page.get(), "goal | step 1", m1);
		assertEquals(1, calls[0]);
		assertEquals(false, m1.isEmbeddingCached());

		// identical snapshot (fresh objects, e.g. after a rejected action) + same step → cache hit
		var m2 = new com.web_auto.orion.model.RunMetrics().startStep(2);
		List<DomElement> second = engine.rankWithCache(page.get(), "goal | step 1", m2);
		assertEquals(1, calls[0]);
		assertEquals(true, m2.isEmbeddingCached());
		assertEquals(first, second);
		assertEquals(true, m2.formatLine().contains("Embed: cached"), m2.formatLine());

		// a changed field value is a miss
		List<DomElement> changed = page.get();
		changed.get(0).setValue("typed");
		engine.rankWithCache(changed, "goal | step 1", null);
		assertEquals(2, calls[0]);

		// same page but the plan moved to another step is a miss
		engine.rankWithCache(changed, "goal | step 2", null);
		assertEquals(3, calls[0]);
	}

	@Test
	void smallElementListsSkipTheEmbeddingClient() {
		int[] calls = { 0 };
		EmbeddingClient fake = new EmbeddingClient() {
			@Override
			public List<Integer> rankBySimilarity(String query, List<String> texts, int topK) {
				calls[0]++;
				List<Integer> idx = new java.util.ArrayList<>();
				for (int i = texts.size() - 1; i >= 0; i--) idx.add(i); // reversed: visible if used
				return idx;
			}
		};
		SnapshotEngine engine = new SnapshotEngine(fake, new VisionClient());

		List<DomElement> small = new java.util.ArrayList<>();
		for (int i = 0; i < 30; i++) small.add(element("item " + i, false));
		DomElement popupRow = element("popup row", true);
		small.add(popupRow);

		var metrics = new com.web_auto.orion.model.RunMetrics().startStep(1);
		List<DomElement> out = engine.rankWithCache(small, "goal | step", metrics);
		assertEquals(0, calls[0]);                       // no embedding call at all
		assertEquals(31, out.size());
		assertSame(popupRow, out.get(0));                // popup-first still applied
		assertSame(small.get(0), out.get(1));            // otherwise page order
		assertEquals(true, metrics.formatLine().contains("Embed: skipped (<=50)"), metrics.formatLine());

		List<DomElement> big = new java.util.ArrayList<>();
		for (int i = 0; i < 60; i++) big.add(element("row " + i, false));
		engine.rankWithCache(big, "goal | step", null);
		assertEquals(1, calls[0]);                       // larger lists are still ranked

		assertEquals(true, SnapshotEngine.shouldSkipEmbedding(50, 50));
		assertEquals(false, SnapshotEngine.shouldSkipEmbedding(51, 50));
	}

	@Test
	void viewportSweepOnlyOnShortSparsePages() {
		assertEquals(true, SnapshotEngine.shouldSweepViewports(2.5, 5, 15));   // short + sparse
		assertEquals(true, SnapshotEngine.shouldSweepViewports(3.0, 5, 15));   // boundary inclusive
		assertEquals(false, SnapshotEngine.shouldSweepViewports(3.5, 5, 15));  // tall page: single viewport
		assertEquals(false, SnapshotEngine.shouldSweepViewports(2.5, 40, 15)); // DOM-rich: vision skipped
		assertEquals(false, SnapshotEngine.shouldSweepViewports(1.0, 5, 15));  // fits one viewport
		assertEquals(true, SnapshotEngine.shouldSweepViewports(2.0, 400, 0));  // vision forced on

		assertEquals(2, SnapshotEngine.sweepViewportCount(1.3));
		assertEquals(3, SnapshotEngine.sweepViewportCount(2.4));
		assertEquals(3, SnapshotEngine.sweepViewportCount(3.0));
	}

	@Test
	void visionMergeDeduplicatesInPageSpaceAcrossScrollOffsets() {
		DomElement dom = scrolled(centered(element("Sign in", false), 100, 100), 0);

		// same viewport spot as the DOM element but captured one viewport lower: different place → kept
		DomElement lower = vision("Promo", 100, 110, 720);
		// within 25px of the DOM element in page space → dropped
		DomElement overDom = vision("Sign in icon", 105, 115, 0);
		// one detection seen in two overlapping screenshots: page y 1000 vs 1005 → one kept
		DomElement first = vision("Play", 400, 280, 720);
		DomElement again = vision("Play", 402, 105, 900);
		// a distinct element further down → kept
		DomElement footer = vision("Contact", 400, 600, 900);

		List<DomElement> merged = SnapshotEngine.mergeVisionElements(List.of(dom),
				List.of(lower, overDom, first, again, footer), SnapshotEngine.VISION_DEDUP_PX);
		assertEquals(List.of(dom, lower, first, footer), merged);
	}

	@Test
	void stickyElementSeenInEveryScreenshotIsKeptOnce() {
		DomElement header0 = vision("Menu", 30, 20, 0);
		DomElement header1 = vision("Menu", 31, 21, 720);   // fixed header, same on-screen spot
		DomElement other1 = vision("Search", 31, 21, 1440); // same spot, different label → kept
		List<DomElement> merged = SnapshotEngine.mergeVisionElements(List.of(),
				List.of(header0, header1, other1), SnapshotEngine.VISION_DEDUP_PX);
		assertEquals(List.of(header0, other1), merged);
	}

	@Test
	void singleScreenshotOutputIsNotDeduplicatedAgainstItself() {
		// two Mirage boxes 10px apart in ONE screenshot stay as Mirage returned them (old behaviour)
		DomElement a = vision("A", 100, 100, 0);
		DomElement b = vision("B", 105, 108, 0);
		assertEquals(List.of(a, b),
				SnapshotEngine.mergeVisionElements(List.of(), List.of(a, b), SnapshotEngine.VISION_DEDUP_PX));
		assertEquals(820.0, SnapshotEngine.pageY(vision("X", 0, 100, 720)), 1e-9);
	}

	private static DomElement vision(String label, double x, double y, double scrollY) {
		DomElement v = scrolled(centered(element(label, false), x, y), scrollY);
		v.setSource("mirage");
		v.setTag("vision");
		return v;
	}

	private static DomElement scrolled(DomElement e, double scrollY) {
		e.setCaptureScrollY(scrollY);
		return e;
	}

	private static DomElement centered(DomElement e, double x, double y) {
		e.setCenterX(x);
		e.setCenterY(y);
		return e;
	}

	private static DomElement element(String text, boolean inPopup) {
		DomElement e = new DomElement();
		e.setUid(text);
		e.setText(text);
		e.setInPopup(inPopup);
		return e;
	}
}
