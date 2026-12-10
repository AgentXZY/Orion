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

	private static DomElement element(String text, boolean inPopup) {
		DomElement e = new DomElement();
		e.setUid(text);
		e.setText(text);
		e.setInPopup(inPopup);
		return e;
	}
}
