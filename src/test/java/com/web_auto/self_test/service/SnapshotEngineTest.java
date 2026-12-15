package com.web_auto.self_test.service;

import static org.junit.jupiter.api.Assertions.assertEquals;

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
