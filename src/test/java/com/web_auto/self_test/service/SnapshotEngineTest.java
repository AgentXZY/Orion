package com.web_auto.self_test.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.util.List;

import org.junit.jupiter.api.Test;

import com.web_auto.self_test.model.DomElement;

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
