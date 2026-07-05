package com.web_auto.self_test.service;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.microsoft.playwright.Page;
import com.web_auto.self_test.model.DomElement;

@Service
public class SnapshotEngine {

    private final ObjectMapper mapper = new ObjectMapper();
    
    private final EmbeddingClient embeddingClient;

    public SnapshotEngine(EmbeddingClient embeddingClient) {
        this.embeddingClient = embeddingClient;
    }

    public List<DomElement> captureInteractiveElements(Page page,String goal) {
        try {
            String json = (String) page.evaluate("""
                (() => {
            		// Global counter persists across snapshots via window object
				    if (!window.__aetherIdCounter) {
				        window.__aetherIdCounter = 0;
				    }
				    
				    const allElements = [];
				    const seenUids = new Set();

                    function safeTrim(val) {
                        return (typeof val === 'string') ? val.trim() : '';
                    }

                    function truncate(str, max) {
                        if (!str || str.length <= max) return str || '';
                        return str.substring(0, max) + '...';
                    }

                    function isVisible(el) {
                        const rect = el.getBoundingClientRect();
                        const style = getComputedStyle(el);
                        return rect.width > 0 && rect.height > 0 &&
                            style.visibility !== 'hidden' &&
                            style.display !== 'none' &&
                            style.opacity !== '0';
                    }

                    function extractLabel(el) {
                        let text = safeTrim(el.innerText) ||
                            safeTrim(el.getAttribute('aria-label')) ||
                            safeTrim(el.value) || 
                            safeTrim(el.placeholder) ||
                            safeTrim(el.getAttribute('title')) ||
                            safeTrim(el.id) ||
                            safeTrim(el.name) ||
                            '';
                        return truncate(text, 80);
                    }

                    function shouldCapture(el) {
                        const tag = el.tagName.toLowerCase();
                        if (['body','html','main','article','section','header','footer','nav','aside'].includes(tag))
                            return false;
                        if (!isVisible(el)) return false;

                        if (el.dataset.aetherId && seenUids.has(el.dataset.aetherId)) return false;

                        const text = extractLabel(el);
                        const isInteractive = ['button','a','input','textarea','select','label','summary'].includes(tag);
                        const hasHandler = el.onclick || el.getAttribute('onclick') ||
                            el.getAttribute('data-action') || getComputedStyle(el).cursor === 'pointer';

                        if (!text && !isInteractive && !hasHandler) return false;

                        const directText = Array.from(el.childNodes)
                            .filter(n => n.nodeType === 3)
                            .map(n => n.textContent.trim())
                            .join(' ');
                        if (!text && directText.length === 0 && el.children.length > 0) return false;

                        return true;
                    }

                    function addElement(el) {
					    // If element already has an ID, check if it's truly unique in this document
					    if (el.dataset.aetherId) {
					        // Check if another element already has this same ID (YouTube clone bug)
					        const existing = document.querySelectorAll('[data-aether-id="' + el.dataset.aetherId + '"]');
					        if (existing.length > 1 && existing[0] !== el) {
					            // This is a clone with a duplicate ID, assign new one
					            window.__aetherIdCounter++;
					            el.dataset.aetherId = "E" + window.__aetherIdCounter;
					        }
					    } else {
					        // Fresh element, assign new unique ID
					        window.__aetherIdCounter++;
					        el.dataset.aetherId = "E" + window.__aetherIdCounter;
					    }
					    
					    if (seenUids.has(el.dataset.aetherId)) return;
					    seenUids.add(el.dataset.aetherId);

                        const tag = el.tagName.toLowerCase();
                        let href = '';
                        if (tag === 'a' && el.href) {
                            href = el.href.substring(0, 80);
                        }

                        allElements.push({
                            uid: el.dataset.aetherId,
                            tag: tag,
                            role: truncate(el.getAttribute('role') || '', 20),
                            type: truncate(el.type || '', 20),
                            text: extractLabel(el),
                            placeholder: truncate(safeTrim(el.placeholder), 40),
                            ariaLabel: truncate(safeTrim(el.getAttribute('aria-label')), 40),
                            value: truncate(safeTrim(safeTrim(el.value)), 40),
                            enabled: !el.disabled && !el.getAttribute('disabled'),
                            href: href
                        });

                        if (el.shadowRoot) collectFromRoot(el.shadowRoot);
                    }

                    function collectFromRoot(root) {
                        const selectors = [
                            'button', 'a[href]', 'input:not([type="hidden"])', 'textarea', 'select', 'label',
                            '[role="button"]', '[role="link"]', '[role="textbox"]', '[role="searchbox"]',
                            '[role="combobox"]', '[role="checkbox"]', '[role="radio"]', '[role="menuitem"]',
                            '[role="tab"]', '[role="option"]', '[role="switch"]',
                            '[tabindex]:not([tabindex="-1"])', '[contenteditable="true"]',
                            '[onclick]', '[data-action]', '[data-toggle]',
                            'summary', 'details',
                            'div[role]', 'span[role]'
                        ].join(',');

                        root.querySelectorAll(selectors).forEach(el => {
                            if (shouldCapture(el)) addElement(el);
                        });
                    }

                    collectFromRoot(document);

                    document.querySelectorAll('iframe').forEach(iframe => {
                        try {
                            if (iframe.contentDocument) collectFromRoot(iframe.contentDocument);
                        } catch (e) {}
                    });

                    return JSON.stringify({elements: allElements});
                })();
            """);

            var root = mapper.readTree(json);
            List<DomElement> elements = mapper.readValue(
                root.get("elements").toString(),
                new TypeReference<List<DomElement>>() {}
            );

            List<DomElement> ranked = rankByRelevance(elements, goal);
            System.out.println("📸 Captured " + elements.size() + " elements, ranked top " + ranked.size());
            return ranked;

        } catch (Exception e) {
            throw new RuntimeException("SnapshotEngine failed", e);
        }
    }
    
 // In SnapshotEngine or a new Ranker
    private List<DomElement> rankByRelevance(List<DomElement> elements, String goal) {
        List<String> texts = elements.stream()
            .map(e -> {
                String combined = String.join(" ",
                    nullToEmpty(e.getText()),
                    nullToEmpty(e.getAriaLabel()),
                    nullToEmpty(e.getPlaceholder()),
                    nullToEmpty(e.getRole()),
                    nullToEmpty(e.getType()),
                    nullToEmpty(e.getTag())
                ).trim();
                return combined.isBlank() ? "element" : combined;
            })
            .collect(Collectors.toList());

        List<Integer> topIndices = embeddingClient.rankBySimilarity(goal, texts, 50);

        List<DomElement> ranked = new ArrayList<>();
        for (int idx : topIndices) {
            ranked.add(elements.get(idx));
        }
        return ranked;
    }

    private String nullToEmpty(String s) {
        return s == null ? "" : s;
    }
}