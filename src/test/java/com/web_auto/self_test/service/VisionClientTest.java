package com.web_auto.self_test.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.web_auto.orion.model.DomElement;
import com.web_auto.orion.service.VisionClient;

/** Pure unit tests for Mirage response parsing (no network). */
class VisionClientTest {

	private final ObjectMapper mapper = new ObjectMapper();

	@Test
	void convertsNormalisedBboxCenterToViewportPixels() throws Exception {
		List<DomElement> out = VisionClient.parseElements(mapper.readTree("""
				{"elements":[{"label":"Search","type":"object","bbox":[100,200,300,400]}]}
				"""), 1280, 720);

		assertEquals(1, out.size());
		DomElement e = out.get(0);
		assertEquals(256.0, e.getCenterX(), 1e-9); // (100+300)/2000 * 1280
		assertEquals(216.0, e.getCenterY(), 1e-9); // (200+400)/2000 * 720
		assertTrue(e.getUid().startsWith("vision-"));
		assertEquals("vision", e.getTag());
		assertEquals("Search", e.getText());
		assertEquals("object", e.getType());
		assertEquals("mirage", e.getSource());
		assertTrue(e.isEnabled());
	}

	@Test
	void skipsMalformedEntries() throws Exception {
		List<DomElement> out = VisionClient.parseElements(mapper.readTree("""
				{"elements":[
				  {"label":"", "bbox":[0,0,10,10]},
				  {"label":"no bbox"},
				  {"label":"short bbox", "bbox":[0,0,10]},
				  {"label":"text bbox", "bbox":["a",0,10,10]},
				  {"label":"ok", "type":"text", "bbox":[0,0,1000,1000]}]}
				"""), 1000, 500);
		assertEquals(1, out.size());
		assertEquals("ok", out.get(0).getText());
		assertEquals(500.0, out.get(0).getCenterX(), 1e-9);
		assertEquals(250.0, out.get(0).getCenterY(), 1e-9);

		assertTrue(VisionClient.parseElements(mapper.readTree("{}"), 1000, 500).isEmpty());
	}

	@Test
	void uidsAreUniquePerElement() throws Exception {
		List<DomElement> out = VisionClient.parseElements(mapper.readTree("""
				{"elements":[{"label":"a","bbox":[0,0,1,1]},{"label":"b","bbox":[0,0,1,1]}]}
				"""), 100, 100);
		assertTrue(!out.get(0).getUid().equals(out.get(1).getUid()));
	}
}
