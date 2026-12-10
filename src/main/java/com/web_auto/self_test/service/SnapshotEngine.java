package com.web_auto.self_test.service;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.microsoft.playwright.Page;
import com.web_auto.self_test.model.DomElement;

/**
 * SnapshotEngine v2 — two critical fixes:
 *
 * 1. STABLE UIDs: Uses crypto.randomUUID() instead of window.__aetherIdCounter.
 *    The counter incremented forever across snapshots, so "E5" on step 2 was
 *    a completely different element than "E5" on step 3. UUID assignment is
 *    now idempotent — if an element already has a data-aether-id, it keeps it.
 *    Fresh elements get a new UUID. No drift across snapshots.
 *
 * 2. VIEWPORT FILTER: Elements positioned outside the visible viewport
 *    (YouTube's "Skip navigation" button at y=-9999, etc.) are excluded.
 *    These cause 30s hover timeouts because Playwright can't reach them.
 */
@Service
public class SnapshotEngine {

    private final ObjectMapper mapper = new ObjectMapper();
    private final EmbeddingClient embeddingClient;

    public SnapshotEngine(EmbeddingClient embeddingClient) {
        this.embeddingClient = embeddingClient;
    }

    public List<DomElement> captureInteractiveElements(Page page, String goal) {
        try {
            String json = (String) page.evaluate("""
                (() => {
                    const allElements = [];
                    const seenUids    = new Set();

                    function safeTrim(val) {
                        return (typeof val === 'string') ? val.trim() : '';
                    }

                    function truncate(str, max) {
                        if (!str || str.length <= max) return str || '';
                        return str.substring(0, max) + '...';
                    }

                    function isVisible(el) {
                        const rect  = el.getBoundingClientRect();
                        const style = getComputedStyle(el);
                        return rect.width  > 0 &&
                               rect.height > 0 &&
                               style.visibility !== 'hidden' &&
                               style.display    !== 'none'   &&
                               style.opacity    !== '0';
                    }

                    function isInOrNearViewport(el) {
                        const rect = el.getBoundingClientRect();
                        const vpW  = window.innerWidth;
                        const vpH  = window.innerHeight;
                        // Allow 300px margin so elements just off-edge are included,
                        // but exclude CSS-pinned off-screen elements (y=-9999 etc.)
                        return rect.bottom > -300 &&
                               rect.right  > -300 &&
                               rect.top    < vpH + 300 &&
                               rect.left   < vpW + 300;
                    }

                    // Text of the <label> / aria-labelledby tied to a form control ("Group", "Artifact")
                    function fieldLabel(el) {
                        try {
                            if (el.labels && el.labels.length) return safeTrim(el.labels[0].innerText);
                            const ids = el.getAttribute('aria-labelledby');
                            if (ids) return ids.split(/\\s+/)
                                .map(id => document.getElementById(id)).filter(Boolean)
                                .map(n => safeTrim(n.innerText)).join(' ');
                        } catch (e) {}
                        return '';
                    }

                    function extractLabel(el) {
                        const tag = el.tagName.toLowerCase();
                        // Form controls: their label says what they are; their value goes in "value"
                        if (['input','textarea','select'].includes(tag)) {
                            const fl = fieldLabel(el);
                            if (fl) return truncate(fl, 80);
                        }
                        const text = safeTrim(el.innerText)                     ||
                            safeTrim(el.getAttribute('aria-label'))             ||
                            safeTrim(el.placeholder)                            ||
                            safeTrim(el.getAttribute('title'))                  ||
                            safeTrim(el.value)                                  ||
                            '';
                        return truncate(text, 80);
                    }

                    // Selected/checked state, incl. custom widgets that only toggle a class
                    function isSelected(el) {
                        if (el.checked || el.selected) return true;
                        if (el.control && el.control.checked) return true;   // <label for=...>
                        for (const a of ['aria-checked','aria-selected','aria-pressed','aria-current']) {
                            const v = el.getAttribute(a);
                            if (v && v !== 'false') return true;
                        }
                        const cls = el.getAttribute('class') || '';
                        return /(^|[\\s_-])(selected|checked|active|is-active)([\\s_-]|$)/i.test(cls);
                    }

                    function shouldCapture(el) {
                        const tag = el.tagName.toLowerCase();
                        if (['body','html','main','article','section',
                             'header','footer','nav','aside'].includes(tag)) return false;
                        if (!isVisible(el))           return false;
                        if (!isInOrNearViewport(el))  return false;  // KEY FIX

                        if (el.dataset.aetherId && seenUids.has(el.dataset.aetherId)) return false;

                        const text         = extractLabel(el);
                        const isInteractive = ['button','a','input','textarea',
                                               'select','label','summary'].includes(tag);
                        const hasHandler   = el.onclick ||
                                             el.getAttribute('onclick') ||
                                             el.getAttribute('data-action') ||
                                             getComputedStyle(el).cursor === 'pointer';

                        if (!text && !isInteractive && !hasHandler) return false;

                        // Skip completely label-less container elements
                        const directText = Array.from(el.childNodes)
                            .filter(n => n.nodeType === 3)
                            .map(n => n.textContent.trim())
                            .join(' ');
                        if (!text && directText.length === 0 && el.children.length > 0) return false;      

                        return true;
                    }

                    function addElement(el) {
                        // STABLE UID: keep existing data-aether-id if unique,
                        // otherwise assign a fresh UUID. Never use a counter.
                        if (!el.dataset.aetherId) {
                            el.dataset.aetherId = crypto.randomUUID();
                        } else {
                            // Check for duplicate (YouTube clones elements with same ID)
                            const dupes = document.querySelectorAll(
                                '[data-aether-id="' + el.dataset.aetherId + '"]');
                            if (dupes.length > 1) {
                                el.dataset.aetherId = crypto.randomUUID();
                            }
                        }

                        if (seenUids.has(el.dataset.aetherId)) return;
                        seenUids.add(el.dataset.aetherId);

                        const tag  = el.tagName.toLowerCase();
                        const href = (tag === 'a' && el.href)
                            ? el.href.substring(0, 80) : '';

                        allElements.push({
                            uid:         el.dataset.aetherId,
                            tag:         tag,
                            role:        truncate(el.getAttribute('role') || '', 20),
                            type:        truncate(el.type   || '', 20),
                            text:        extractLabel(el),
                            placeholder: truncate(safeTrim(el.placeholder), 40),
                            ariaLabel:   truncate(safeTrim(el.getAttribute('aria-label')), 40),
                            value:       truncate(safeTrim(el.value), 40),
                            enabled:     !el.disabled && !el.getAttribute('disabled'),
                            selected:    isSelected(el),
                            href:        href
                        });

                        if (el.shadowRoot) collectFromRoot(el.shadowRoot);
                    }

                    function collectFromRoot(root) {
                        const selectors = [
                            'button', 'a[href]', 'input:not([type="hidden"])',
                            'textarea', 'select', 'label',
                            '[role="button"]', '[role="link"]', '[role="textbox"]',
                            '[role="searchbox"]', '[role="combobox"]',
                            '[role="checkbox"]', '[role="radio"]',
                            '[role="menuitem"]', '[role="tab"]', '[role="option"]',
                            '[tabindex]:not([tabindex="-1"])',
                            '[contenteditable="true"]',
                            '[onclick]', '[data-action]',
                            'summary', 'div[role]', 'span[role]'
                        ].join(',');

                        root.querySelectorAll(selectors).forEach(el => {
                            if (shouldCapture(el)) addElement(el);
                        });
                    }

                    collectFromRoot(document);

                    // Also capture from iframes (same-origin only)
                    document.querySelectorAll('iframe').forEach(iframe => {
                        try {
                            if (iframe.contentDocument)
                                collectFromRoot(iframe.contentDocument);
                        } catch (e) {}
                    });

                    return JSON.stringify({ elements: allElements });
                })()
            """);

            var root = mapper.readTree(json);
            List<DomElement> elements = mapper.readValue(
                root.get("elements").toString(),
                new TypeReference<List<DomElement>>() {}
            );

            List<DomElement> ranked = rankByRelevance(elements, goal);
            System.out.println("📸 Captured " + elements.size()
                + " elements, embedding-ranked top " + ranked.size());
            return ranked;

        } catch (Exception e) {
            throw new RuntimeException("SnapshotEngine failed", e);
        }
    }

    // ── Page state (for planner/executor context) ─────────────────────────────

    private static final int PAGE_TEXT_LIMIT = 1500;

    /**
     * Cheap, deterministic summary of what the page currently shows:
     * title, top headings and the start of the rendered text. Lets the models
     * verify outcomes ("item added to cart", "results for ...") instead of guessing.
     */
    public String capturePageState(Page page) {
        try {
            String json = (String) page.evaluate("""
                (() => {
                    const clean = s => (s || '').replace(/\\s+/g, ' ').trim();
                    const headings = Array.from(document.querySelectorAll('h1,h2,h3'))
                        .map(h => clean(h.innerText)).filter(Boolean).slice(0, 8);
                    const dialog = document.querySelector('[role="dialog"],[role="alertdialog"],dialog[open]');
                    return JSON.stringify({
                        title: document.title || '',
                        headings: headings,
                        dialog: dialog ? clean(dialog.innerText).substring(0, 300) : '',
                        text: document.body ? clean(document.body.innerText) : ''
                    });
                })()
            """);
            var node = mapper.readTree(json);
            String text = node.path("text").asText("");
            if (text.length() > PAGE_TEXT_LIMIT) text = text.substring(0, PAGE_TEXT_LIMIT) + "...";

            StringBuilder sb = new StringBuilder();
            sb.append("Title: ").append(node.path("title").asText("")).append('\n');
            List<String> headings = new ArrayList<>();
            node.path("headings").forEach(h -> headings.add(h.asText()));
            if (!headings.isEmpty()) sb.append("Headings: ").append(String.join(" | ", headings)).append('\n');
            String dialog = node.path("dialog").asText("");
            if (!dialog.isBlank()) sb.append("Open dialog: ").append(dialog).append('\n');
            sb.append("Visible text: ").append(text);
            return sb.toString();
        } catch (Exception e) {
            return "Title: (unavailable — page may still be loading)";
        }
    }

    /**
     * Starts counting DOM mutations (attributes incl. class, child nodes, text).
     * Call right before an action, then {@link #hasChangedSinceTracking}.
     * A MutationObserver catches class-only changes (custom radio buttons, tabs)
     * that a text/URL fingerprint misses.
     */
    public void startChangeTracking(Page page) {
        try {
            page.evaluate("""
                (() => {
                    if (window.__aetherObserver) window.__aetherObserver.disconnect();
                    window.__aetherMutations = 0;
                    window.__aetherObserver = new MutationObserver(list => {
                        for (const m of list) {
                            if (m.type === 'attributes' && m.attributeName === 'data-aether-id') continue;
                            window.__aetherMutations++;
                        }
                    });
                    window.__aetherObserver.observe(document,
                        { subtree: true, childList: true, attributes: true, characterData: true });
                })()
            """);
        } catch (Exception ignored) {
            // Page mid-navigation: hasChangedSinceTracking will report a change.
        }
    }

    /** True if the URL changed, the document was replaced, or the DOM mutated. Never throws. */
    public boolean hasChangedSinceTracking(Page page, String urlBefore) {
        try {
            if (!page.url().equals(urlBefore)) return true;
            Object n = page.evaluate(
                "() => (typeof window.__aetherMutations === 'number') ? window.__aetherMutations : -1");
            return ((Number) n).intValue() != 0; // -1: new document (navigation)
        } catch (Exception e) {
            return true; // navigation in progress
        }
    }

    /** Login / CAPTCHA / verification wall that a human should handle. */
    public boolean isAuthWall(Page page) {
        try {
            String url = page.url().toLowerCase().split("[?#]")[0]; // ignore query (search terms)
            if (url.matches(".*(signin|sign-in|/login|captcha|/challenge|/verify).*")) return true;
            Object hasPassword = page.evaluate("""
                (() => Array.from(document.querySelectorAll('input[type="password"]'))
                    .some(el => { const r = el.getBoundingClientRect();
                                  return r.width > 0 && r.height > 0; }))()
            """);
            return Boolean.TRUE.equals(hasPassword);
        } catch (Exception e) {
            return false;
        }
    }

    // ── Embedding ranking ─────────────────────────────────────────────────────

    private List<DomElement> rankByRelevance(List<DomElement> elements, String goal) {
        if (elements.isEmpty()) return elements;

        List<String> texts = elements.stream()
            .map(e -> String.join(" ",
                nullToEmpty(e.getText()),
                nullToEmpty(e.getAriaLabel()),
                nullToEmpty(e.getPlaceholder()),
                nullToEmpty(e.getRole()),
                nullToEmpty(e.getType()),
                nullToEmpty(e.getTag())
            ).trim())
            .map(t -> t.isBlank() ? "element" : t)
            .collect(Collectors.toList());

        List<Integer> topIndices = embeddingClient.rankBySimilarity(goal, texts, 50);

        List<DomElement> ranked = new ArrayList<>();
        for (int idx : topIndices) ranked.add(elements.get(idx));
        return ranked;
    }

    private String nullToEmpty(String s) {
        return s == null ? "" : s;
    }
}