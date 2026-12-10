package com.web_auto.self_test.service;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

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
}
