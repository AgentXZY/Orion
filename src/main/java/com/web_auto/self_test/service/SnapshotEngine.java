package com.web_auto.self_test.service;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.microsoft.playwright.Page;
import com.web_auto.self_test.model.DomElement;
import com.web_auto.self_test.model.RunMetrics.Stage;
import com.web_auto.self_test.model.RunMetrics.StepMetrics;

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
    private final VisionClient visionClient;

    /** Vision elements closer than this (px) to a DOM element are duplicates of it. */
    static final double VISION_DEDUP_PX = 25;

    /**
     * Mirage vision runs only when the DOM capture finds fewer elements than this
     * (unhydrated pages, canvas apps, custom players). &lt;= 0 forces vision every step.
     */
    @Value("${aether.vision.dom-threshold:15}")
    private int visionDomThreshold = 15;

    public SnapshotEngine(EmbeddingClient embeddingClient, VisionClient visionClient) {
        this.embeddingClient = embeddingClient;
        this.visionClient = visionClient;
    }

    /**
     * @param query   text to rank elements against: the goal plus the current plan step
     * @param metrics step timing to record DOM / Vision / Embedding into; may be null
     */
    public List<DomElement> captureInteractiveElements(Page page, String query, StepMetrics metrics) {
        try {
            long domStart = System.nanoTime();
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

                    // Exclude CSS-pinned hidden elements (y=-9999, far-left skip links,
                    // horizontal carousel overflow). Content below/above the fold is kept:
                    // it is reachable by scrolling and is flagged "offscreen".
                    function isOnPage(el) {
                        const rect   = el.getBoundingClientRect();
                        const docTop = rect.top + window.scrollY;
                        const docLeft = rect.left + window.scrollX;
                        return docTop > -100 && docLeft > -100 &&
                               rect.left < window.innerWidth + 300;
                    }

                    function isInViewport(el) {
                        const rect = el.getBoundingClientRect();
                        return rect.bottom > 0 && rect.top < window.innerHeight &&
                               rect.right > 0 && rect.left < window.innerWidth;
                    }

                    // Open dialog / dropdown / autocomplete list the element belongs to
                    // Semantic popups: always trusted
                    const POPUP_STRONG = [
                        '[role="dialog"]', '[role="alertdialog"]', 'dialog[open]', '[aria-modal="true"]',
                        '[role="listbox"]', '[role="menu"]'
                    ].join(',');
                    // Class-name popups: only trusted when the container floats over the page
                    // (fixed/absolute). Otherwise sites with "dropdown"/"popup" wrappers everywhere
                    // would flood the popup slots and push real controls (e.g. Search) out.
                    const POPUP_WEAK = [
                        '[class*="dialog"]', '[class*="modal"]', '[class*="popover"]', '[class*="popup"]',
                        '[class*="dropdown"]', '[class*="autocomplete"]', '[class*="suggest"]'
                    ].join(',');
                    const isRoot = n => n === document.body || n === document.documentElement;
                    const floatCache = new Map();
                    function isFloating(container) {
                        if (floatCache.has(container)) return floatCache.get(container);
                        let n = container, floating = false;
                        for (let i = 0; i < 4 && n && !isRoot(n); i++, n = n.parentElement) {
                            const p = getComputedStyle(n).position;
                            if (p === 'fixed' || p === 'absolute') { floating = true; break; }
                        }
                        floatCache.set(container, floating);
                        return floating;
                    }
                    function inPopup(el) {
                        try {
                            const strong = el.closest(POPUP_STRONG);
                            if (strong && !isRoot(strong)) return true;
                            const weak = el.closest(POPUP_WEAK);
                            return !!weak && !isRoot(weak) && isFloating(weak);
                        } catch (e) { return false; }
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
                        if (text.length > 0 && text.length <= 3) return truncate(withContext(el, text), 80);
                        return truncate(text, 80);
                    }

                    // Very short labels ("7", "+", "x") are ambiguous: prefer a longer
                    // aria-label/title (date pickers: "Thursday, January 7, 2027"), else add
                    // the nearest heading/caption (e.g. the calendar's month) as context.
                    function withContext(el, text) {
                        for (const a of ['aria-label', 'title', 'data-date', 'datetime']) {
                            const v = safeTrim(el.getAttribute(a));
                            if (v.length > text.length) return v;
                        }
                        let n = el.parentElement;
                        for (let i = 0; i < 6 && n && !isRoot(n); i++, n = n.parentElement) {
                            const al = safeTrim(n.getAttribute('aria-label'));
                            if (al && al.length < 40) return text + ' (' + al + ')';
                            const head = n.querySelector(
                                'caption,h1,h2,h3,h4,h5,[class*="title"],[class*="caption"],[class*="month"]');
                            if (head && !head.contains(el)) {
                                const h = safeTrim(head.innerText).replace(/\\s+/g, ' ');
                                if (h && h.length < 40) return text + ' (' + h + ')';
                            }
                        }
                        return text;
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
                        // Never capture the agent's own HUD / cursor overlay
                        if (el.closest && el.closest('#aether-overlay-root, [data-aether-ignore="true"]')) return false;
                        if (['body','html','main','article','section',
                             'header','footer','nav','aside'].includes(tag)) return false;
                        if (!isVisible(el))           return false;
                        if (!isOnPage(el))            return false;  // KEY FIX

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

                    // Trigger that opens a popup/modal/menu (raw attributes: el.href is already absolute)
                    function opensPopup(el) {
                        const hp = (el.getAttribute('aria-haspopup') || '').toLowerCase();
                        if (hp && hp !== 'false') return true;
                        if (el.hasAttribute('data-toggle') || el.hasAttribute('data-bs-toggle')) return true;
                        const raw = (el.getAttribute('href') || '').trim();
                        return raw.length > 1 && raw.startsWith('#');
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
                        const rect = el.getBoundingClientRect();

                        // Password / card-number fields: never send their contents to the LLM or logs.
                        // Their label ("Password") is kept, but never derived from the value.
                        const autocomplete = safeTrim(el.getAttribute('autocomplete'));
                        const secret = (el.type || '').toLowerCase() === 'password'
                            || /current-password|new-password|cc-number/i.test(autocomplete);
                        const safeLabel = () => truncate(fieldLabel(el)
                            || safeTrim(el.getAttribute('aria-label')) || safeTrim(el.placeholder)
                            || safeTrim(el.getAttribute('title')) || '[REDACTED]', 80);

                        allElements.push({
                            uid:         el.dataset.aetherId,
                            tag:         tag,
                            role:        truncate(el.getAttribute('role') || '', 20),
                            type:        truncate(el.type   || '', 20),
                            text:        secret ? safeLabel() : extractLabel(el),
                            placeholder: truncate(safeTrim(el.placeholder), 40),
                            ariaLabel:   truncate(safeTrim(el.getAttribute('aria-label')), 40),
                            value:       secret ? (safeTrim(el.value) ? '[REDACTED]' : '')
                                                : truncate(safeTrim(el.value), 40),
                            autocomplete: truncate(autocomplete, 40),
                            enabled:     !el.disabled && !el.getAttribute('disabled'),
                            selected:    isSelected(el),
                            inPopup:     inPopup(el),
                            offscreen:   !isInViewport(el),
                            href:        href,
                            opensPopup:  opensPopup(el),
                            centerX:     rect.left + rect.width  / 2,
                            centerY:     rect.top  + rect.height / 2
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
                            'summary', 'div[role]', 'span[role]',
                            // Rows of open dialogs / dropdowns / autocomplete lists. These are
                            // often plain <li>/<div> with no role, tabindex or onclick.
                            '[role="listbox"] li', '[role="dialog"] li', 'dialog li',
                            '[aria-modal="true"] li', '[class*="dialog"] li', '[class*="modal"] li',
                            '[class*="dropdown"] li', '[class*="autocomplete"] li', '[class*="suggest"] li',
                            '[class*="autocomplete"] [class*="item"]', '[class*="suggest"] [class*="item"]',
                            '[role="treeitem"]', '[role="gridcell"]'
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

                    // Popup items first, then visible, then off-screen; cap to bound embedding cost
                    // Popup text-entry controls (a modal's search box) rank above the popup's rows,
                    // so a modal with hundreds of rows cannot push them past the 300 cap.
                    const NON_TEXT = ['button','submit','checkbox','radio','image','reset','hidden'];
                    const isFormCtl = e => (e.tag === 'input' && !NON_TEXT.includes((e.type || '').toLowerCase()))
                        || e.tag === 'textarea' || e.tag === 'select'
                        || ['searchbox','combobox','textbox'].includes((e.role || '').toLowerCase());
                    const rank = e => (e.inPopup ? (isFormCtl(e) ? -1 : 0) : 2) + (e.offscreen ? 1 : 0);
                    allElements.sort((a, b) => rank(a) - rank(b));
                    return JSON.stringify({
                        elements:       allElements.slice(0, 300),
                        viewportWidth:  window.innerWidth,
                        viewportHeight: window.innerHeight,
                        scrollY:        window.scrollY,
                        scrollHeight:   document.documentElement.scrollHeight
                    });
                })()
            """);
            record(metrics, Stage.DOM, domStart);

            var root = mapper.readTree(json);
            List<DomElement> elements = mapper.readValue(
                root.get("elements").toString(),
                new TypeReference<List<DomElement>>() {}
            );
            elements.forEach(SnapshotEngine::redactSensitive); // backstop for the JS redaction

            int    viewportWidth  = root.path("viewportWidth").asInt(0);
            int    viewportHeight = root.path("viewportHeight").asInt(0);
            double scrollY        = root.path("scrollY").asDouble(0);
            double ratio = root.path("scrollHeight").asDouble(0) / Math.max(viewportHeight, 1);
            for (DomElement e : elements) e.setCaptureScrollY(scrollY);

            int domCount = elements.size();
            if (visionClient.isEnabled()) {
                if (shouldRunVision(domCount, visionDomThreshold)) {
                    long visionStart = System.nanoTime();
                    List<DomElement> vision;
                    if (shouldSweepViewports(ratio, domCount, visionDomThreshold)) {
                        int count = sweepViewportCount(ratio);
                        System.out.println("🧭 Short page (height " + String.format("%.1f", ratio)
                            + "× viewport) — Mirage sweep over " + count + " viewports");
                        vision = sweepVisionElements(page, viewportWidth, viewportHeight, count, scrollY);
                    } else {
                        vision = detectVisionElements(page, viewportWidth, viewportHeight);
                        for (DomElement v : vision) v.setCaptureScrollY(scrollY);
                    }
                    record(metrics, Stage.VISION, visionStart);
                    elements = mergeVisionElements(elements, vision, VISION_DEDUP_PX);
                } else {
                    System.out.println("⚡ Skipping Mirage vision (DOM already found " + domCount + " elements)");
                }
            }

            List<DomElement> ranked = rankWithCache(elements, query, metrics);
            System.out.println("📸 Captured " + domCount + " elements (+" + (elements.size() - domCount)
                + " vision), embedding-ranked top " + ranked.size());
            return ranked;

        } catch (Exception e) {
            throw new RuntimeException("SnapshotEngine failed", e);
        }
    }

    private static void record(StepMetrics metrics, Stage stage, long startNanos) {
        if (metrics != null) metrics.addSince(stage, startNanos);
    }

    // ── Mirage vision (hybrid DOM + vision) ───────────────────────────────────

    /** Vision only when the DOM found few elements, or always when threshold &lt;= 0. */
    static boolean shouldRunVision(int domCount, int threshold) {
        return threshold <= 0 || domCount < threshold;
    }

    /** Screenshot of the viewport → Mirage elements. Empty if disabled or anything fails. */
    private List<DomElement> detectVisionElements(Page page, int viewportWidth, int viewportHeight) {
        if (!visionClient.isEnabled() || viewportWidth <= 0 || viewportHeight <= 0) return List.of();
        try {
            byte[] screenshot = page.screenshot(visionShot()); // viewport only: matches the coordinate space
            return visionClient.detectElements(screenshot, viewportWidth, viewportHeight);
        } catch (Exception e) {
            System.out.println("⚠️  Screenshot for vision failed: " + e.getMessage());
            return List.of();
        }
    }

    /** Mirage must not detect the agent's own HUD/cursor as page elements: hide it in the shot. */
    private static Page.ScreenshotOptions visionShot() {
        return new Page.ScreenshotOptions().setStyle("#aether-overlay-root { visibility: hidden !important; }");
    }

    // ── Short-page multi-viewport sweep ───────────────────────────────────────

    static final double SWEEP_MAX_RATIO = 3.0;
    static final int    SWEEP_MAX_VIEWPORTS = 3;
    private static final int SWEEP_SETTLE_MS = 150;

    /**
     * Sweep several viewports only on short pages (1 &lt; height/viewport &lt;= 3) where
     * vision runs anyway. Tall pages and DOM-rich pages keep the old behaviour.
     */
    static boolean shouldSweepViewports(double ratio, int domCount, int threshold) {
        return shouldRunVision(domCount, threshold) && ratio > 1.0 && ratio <= SWEEP_MAX_RATIO;
    }

    static int sweepViewportCount(double ratio) {
        return (int) Math.max(1, Math.min(SWEEP_MAX_VIEWPORTS, Math.ceil(ratio)));
    }

    /**
     * Screenshots up to {@code count} viewports (scrolling by one viewport height from
     * the top), runs Mirage on them in parallel and tags each detection with the
     * scroll offset of its screenshot. The original scroll position is always restored.
     * Mirage runs on the screenshots one after another (see below).
     */
    private List<DomElement> sweepVisionElements(Page page, int vw, int vh, int count, double originalScrollY) {
        List<byte[]> shots = new ArrayList<>();
        List<Double> offsets = new ArrayList<>();
        try {
            for (int i = 0; i < count; i++) {
                double actual = scrollWindowTo(page, (double) i * vh);
                page.waitForTimeout(SWEEP_SETTLE_MS); // lazy content
                if (!offsets.isEmpty() && actual <= offsets.get(offsets.size() - 1)) break; // hit the bottom
                shots.add(page.screenshot(visionShot()));
                offsets.add(actual);
            }
        } catch (Exception e) {
            System.out.println("⚠️  Vision sweep stopped early: " + e.getMessage());
        } finally {
            try { scrollWindowTo(page, originalScrollY); } catch (Exception ignored) {}
        }

        // Sequential on purpose: concurrent requests contend for the local Mirage model
        // and push each other past the HTTP timeout
        List<DomElement> all = new ArrayList<>();
        for (int i = 0; i < shots.size(); i++) {
            double offset = offsets.get(i);
            for (DomElement v : visionClient.detectElements(shots.get(i), vw, vh)) { // never throws
                v.setCaptureScrollY(offset);
                double yNow = pageY(v) - originalScrollY; // position in the view the agent is on
                v.setOffscreen(yNow < 0 || yNow >= vh);
                all.add(v);
            }
        }
        return all;
    }

    /** Instant (no smooth-scroll animation) window scroll; returns the real scrollY. */
    private static double scrollWindowTo(Page page, double y) {
        Object actual = page.evaluate(
            "y => { window.scrollTo({ top: y, left: window.scrollX, behavior: 'instant' }); return window.scrollY; }", y);
        return actual instanceof Number n ? n.doubleValue() : y;
    }

    /** Page-space Y of an element's center (viewport Y + scroll offset at capture). */
    public static double pageY(DomElement e) {
        return e.getCenterY() + (e.getCaptureScrollY() == null ? 0 : e.getCaptureScrollY());
    }

    /**
     * DOM elements plus every vision element that is not a duplicate. Distances are
     * measured in page space, so detections from different scroll offsets compare
     * correctly. A vision element is a duplicate if it is within {@code minDistancePx} of:
     * a DOM element; a kept vision element from another screenshot (overlapping
     * viewports); or — same label at the same on-screen spot in another screenshot —
     * a sticky/fixed element that every screenshot shows.
     */
    static List<DomElement> mergeVisionElements(List<DomElement> dom, List<DomElement> vision,
                                                double minDistancePx) {
        List<DomElement> merged = new ArrayList<>(dom);
        if (vision == null) return merged;
        List<DomElement> kept = new ArrayList<>();
        for (DomElement v : vision) {
            if (v.getCenterX() == null || v.getCenterY() == null) continue;
            boolean duplicate = dom.stream()
                .filter(d -> d.getCenterX() != null && d.getCenterY() != null)
                .anyMatch(d -> pageDistance(d, v) <= minDistancePx);
            for (int i = 0; !duplicate && i < kept.size(); i++) {
                DomElement k = kept.get(i);
                if (sameCapture(k, v)) continue; // one screenshot: keep Mirage's own output as-is
                duplicate = pageDistance(k, v) <= minDistancePx
                    || (Objects.equals(k.getText(), v.getText())
                        && Math.hypot(k.getCenterX() - v.getCenterX(),
                                      k.getCenterY() - v.getCenterY()) <= minDistancePx);
            }
            if (!duplicate) {
                merged.add(v);
                kept.add(v);
            }
        }
        return merged;
    }

    private static double pageDistance(DomElement a, DomElement b) {
        return Math.hypot(a.getCenterX() - b.getCenterX(), pageY(a) - pageY(b));
    }

    private static boolean sameCapture(DomElement a, DomElement b) {
        return Objects.equals(a.getCaptureScrollY() == null ? 0.0 : a.getCaptureScrollY(),
                              b.getCaptureScrollY() == null ? 0.0 : b.getCaptureScrollY());
    }

    // ── Page state (for planner/executor context) ─────────────────────────────

    private static final int PAGE_TEXT_LIMIT = 1500;

    /**
     * Cheap, deterministic summary of what the page currently shows:
     * title, top headings and the start of the rendered text. Lets the models
     * verify outcomes ("item added to cart", "results for ...") instead of guessing.
     */
    public String capturePageState(Page page) {
        return capturePageState(page, PAGE_TEXT_LIMIT);
    }

    /** Same as {@link #capturePageState(Page)} with a custom visible-text cap (pre-flight reads more). */
    public String capturePageState(Page page, int textLimit) {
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
            if (text.length() > textLimit) text = text.substring(0, textLimit) + "...";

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
                        // The agent's own target highlight box and HUD/cursor overlay are not page changes
                        const isOwn = n => {
                            const e = n && (n.nodeType === 1 ? n : n.parentElement);
                            return !!e && (e.id === '__aether_hl' || e.id === 'aether-overlay-root'
                                || !!(e.closest && e.closest('#aether-overlay-root')));
                        };
                        for (const m of list) {
                            if (m.type === 'attributes' && m.attributeName === 'data-aether-id') continue;
                            if (isOwn(m.target)) continue;
                            if (m.type === 'childList') {
                                const nodes = [...m.addedNodes, ...m.removedNodes];
                                if (nodes.length > 0 && nodes.every(isOwn)) continue;
                            }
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

    private static final int RANKED_LIMIT = 50;
    private static final int POPUP_LIMIT  = 25;

    /**
     * Keeps open-popup items (dialog / dropdown / autocomplete rows) first, then
     * fills up with the embedding-ranked rest. Popup rows are what the user is
     * looking at; they must not be cut by a goal-similarity ranking.
     */
    static List<DomElement> popupFirst(List<DomElement> elements, List<Integer> rankedIdx, int limit) {
        List<DomElement> result = new ArrayList<>();
        // 1. Reserved top slots: text-entry controls inside the open popup (its search /
        //    filter box). A modal with hundreds of rows must never evict them.
        for (int idx : rankedIdx) {
            DomElement e = elements.get(idx);
            if (e.isInPopup() && isFormControl(e) && result.size() < limit) result.add(e);
        }
        // 2. Remaining popup slots: the popup's rows / options
        for (int idx : rankedIdx) {
            DomElement e = elements.get(idx);
            if (e.isInPopup() && result.size() < POPUP_LIMIT && !result.contains(e)) result.add(e);
        }
        for (int idx : rankedIdx) {
            if (result.size() >= limit) break;
            DomElement e = elements.get(idx);
            if (!result.contains(e)) result.add(e);
        }
        return result;
    }

    /**
     * Text-entry form control: input (not button/checkbox/radio-like), textarea, select,
     * or role searchbox / combobox / textbox. Checkbox rows are deliberately excluded,
     * otherwise a filter modal with 100 checkboxes would claim every reserved slot.
     */
    static boolean isFormControl(DomElement e) {
        String tag  = e.getTag()  == null ? "" : e.getTag().toLowerCase();
        String role = e.getRole() == null ? "" : e.getRole().toLowerCase();
        String type = e.getType() == null ? "" : e.getType().toLowerCase();
        if (tag.equals("input"))
            return !List.of("button", "submit", "checkbox", "radio", "image", "reset", "hidden").contains(type);
        return tag.equals("textarea") || tag.equals("select")
            || role.equals("searchbox") || role.equals("combobox") || role.equals("textbox");
    }

    // ── Change-gated embedding cache ──────────────────────────────────────────

    private String cachedRankKey;
    private List<DomElement> cachedRanked;

    /**
     * Element lists this small skip the EmbeddingClient: they already fit the ranked
     * budget. The executor prompt is capped separately (aether.llm.max-elements, 40):
     * set this to that cap if lists of 41..50 should still be relevance-ordered.
     */
    @Value("${aether.embedding.skip-max-elements:50}")
    int embeddingSkipMax = 50;

    static boolean shouldSkipEmbedding(int size, int skipMax) {
        return size <= skipMax;
    }

    /** Page order (popup → visible → off-screen, from the capture script), still popup-first. */
    static List<DomElement> pageOrder(List<DomElement> elements) {
        List<Integer> idx = new ArrayList<>();
        for (int i = 0; i < elements.size(); i++) idx.add(i);
        return popupFirst(elements, idx, RANKED_LIMIT);
    }

    /**
     * Embedding ranking, reused when neither the page (element signature) nor the
     * query (goal + current plan step) changed since the last call — e.g. after a
     * rejected action — so no embedding call is made for an identical snapshot.
     */
    synchronized List<DomElement> rankWithCache(List<DomElement> elements, String query, StepMetrics metrics) {
        // A list that already fits the ranked budget needs no ranking at all
        if (shouldSkipEmbedding(elements.size(), embeddingSkipMax)) {
            if (metrics != null) metrics.markEmbeddingSkipped("<=" + embeddingSkipMax);
            return pageOrder(elements);
        }
        String key = elementsSignature(elements) + "|" + nullToEmpty(query);
        if (key.equals(cachedRankKey) && cachedRanked != null) {
            if (metrics != null) metrics.markEmbeddingCached();
            System.out.println("♻️  Page and step unchanged — reusing the cached element ranking");
            return new ArrayList<>(cachedRanked);
        }
        long embedStart = System.nanoTime();
        List<DomElement> ranked = rankByRelevance(elements, query);
        record(metrics, Stage.EMBEDDING, embedStart);
        cachedRankKey = key;
        cachedRanked = List.copyOf(ranked);
        return ranked;
    }

    /**
     * SHA-256 over everything that can change what the executor sees. Vision uids are
     * regenerated every snapshot, so vision elements are identified by label + position.
     */
    static String elementsSignature(List<DomElement> elements) {
        try {
            var digest = java.security.MessageDigest.getInstance("SHA-256");
            for (DomElement e : elements) {
                String line = String.join("\u0001",
                    "mirage".equals(e.getSource()) ? "vision" : String.valueOf(e.getUid()),
                    String.valueOf(e.getTag()), String.valueOf(e.getRole()), String.valueOf(e.getType()),
                    String.valueOf(e.getText()), String.valueOf(e.getValue()),
                    String.valueOf(e.getAriaLabel()), String.valueOf(e.getPlaceholder()),
                    String.valueOf(e.getHref()),
                    e.isSelected() + "," + e.isInPopup() + "," + e.isOffscreen() + "," + e.isEnabled(),
                    e.getCenterX() == null ? "" : String.valueOf(Math.round(e.getCenterX())),
                    e.getCenterY() == null ? "" : String.valueOf(Math.round(e.getCenterY())),
                    e.getCaptureScrollY() == null ? "" : String.valueOf(Math.round(e.getCaptureScrollY()))) + "\n";
                digest.update(line.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
            return java.util.HexFormat.of().formatHex(digest.digest());
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e); // SHA-256 is always available
        }
    }

    // ── Sensitive-input redaction ─────────────────────────────────────────────

    static final String REDACTED = "[REDACTED]";

    /** Password field, or autocomplete current-password / new-password / cc-number. */
    static boolean isSensitiveInput(DomElement e) {
        if (e == null) return false;
        String type = e.getType() == null ? "" : e.getType().toLowerCase();
        String ac   = e.getAutocomplete() == null ? "" : e.getAutocomplete().toLowerCase();
        return type.equals("password") || ac.contains("current-password")
            || ac.contains("new-password") || ac.contains("cc-number");
    }

    /** Replaces a sensitive field's captured value (and any text equal to it) with [REDACTED]. */
    static void redactSensitive(DomElement e) {
        if (!isSensitiveInput(e)) return;
        String value = e.getValue();
        if (value != null && !value.isBlank() && !REDACTED.equals(value)) {
            if (value.equals(e.getText())) e.setText(REDACTED);
            e.setValue(REDACTED);
        }
    }

    /** @param query the goal plus the current plan step, so ranking follows what we're doing now */
    private List<DomElement> rankByRelevance(List<DomElement> elements, String query) {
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

        // Rank everything, then apply popup-first + limit
        List<Integer> allRanked = embeddingClient.rankBySimilarity(query, texts, texts.size());
        return popupFirst(elements, allRanked, RANKED_LIMIT);
    }

    /**
     * Texts of the visible suggestion/option rows currently open (after typing into
     * an autocomplete field). Empty if none. Never throws.
     */
    public List<String> visibleSuggestions(Page page) {
        try {
            String json = (String) page.evaluate("""
                (() => {
                    const sel = '[role="option"], [role="listbox"] li, [class*="autocomplete"] li, '
                              + '[class*="suggest"] li, [class*="dropdown"] li, [role="dialog"] li, '
                              + '[class*="dialog"] li, [class*="modal"] li';
                    const out = [];
                    for (const el of document.querySelectorAll(sel)) {
                        const r = el.getBoundingClientRect();
                        if (r.width === 0 || r.height === 0) continue;
                        if (r.bottom < 0 || r.top > window.innerHeight) continue;
                        const t = (el.innerText || '').replace(/\\s+/g, ' ').trim();
                        if (t && !out.includes(t)) out.push(t.substring(0, 60));
                        if (out.length >= 8) break;
                    }
                    return JSON.stringify(out);
                })()
            """);
            List<String> out = new ArrayList<>();
            mapper.readTree(json).forEach(n -> out.add(n.asText()));
            return out;
        } catch (Exception e) {
            return List.of();
        }
    }

    // ── Live-DOM evidence for the double-toggle guard and the pre-flight check ──

    /** Same popup containers the element capture uses (strong = semantic, weak = floating class names). */
    private static final String POPUP_JS = """
        const POPUP_STRONG = '[role="dialog"],[role="alertdialog"],dialog[open],[aria-modal="true"],[role="listbox"],[role="menu"]';
        const POPUP_WEAK = '[class*="dialog"],[class*="modal"],[class*="popover"],[class*="popup"],'
                         + '[class*="dropdown"],[class*="autocomplete"],[class*="suggest"]';
        const isRoot = n => n === document.body || n === document.documentElement;
        const floats = c => { for (let n = c, i = 0; i < 4 && n && !isRoot(n); i++, n = n.parentElement) {
            const p = getComputedStyle(n).position; if (p === 'fixed' || p === 'absolute') return true; } return false; };
        const inPopup = el => { const s = el.closest(POPUP_STRONG); if (s && !isRoot(s)) return true;
            const w = el.closest(POPUP_WEAK); return !!w && !isRoot(w) && floats(w); };
        """;

    /**
     * Short title of an element: its first non-empty text line ("Spring Web" for a dependency
     * row whose second line is a description), else its aria-label. "" if not found. Never throws.
     */
    public String itemTitle(Page page, String uid) {
        if (uid == null || uid.isBlank()) return "";
        try {
            Object t = page.evaluate("""
                uid => {
                    const el = document.querySelector('[data-aether-id="' + uid + '"]');
                    if (!el) return '';
                    const line = (el.innerText || '').split('\\n').map(s => s.trim()).find(Boolean);
                    return (line || el.getAttribute('aria-label') || '').substring(0, 80);
                }
                """, uid);
            return t == null ? "" : t.toString().trim();
        } catch (Exception e) {
            return "";
        }
    }

    /**
     * True if {@code title} is visible as page text OUTSIDE any open dialog/dropdown (and outside
     * the agent's own HUD) — e.g. an added dependency listed on the main form while its row is
     * also shown in the open "Add dependencies" modal. Case/space-insensitive. Never throws.
     */
    public boolean isShownOutsidePopups(Page page, String title) {
        if (title == null || title.isBlank()) return false;
        try {
            Object r = page.evaluate("t => {" + POPUP_JS + """
                    const want = t.replace(/\\s+/g, ' ').trim().toLowerCase();
                    const walker = document.createTreeWalker(document.body || document.documentElement, NodeFilter.SHOW_TEXT);
                    const parts = [];
                    for (let n = walker.nextNode(); n; n = walker.nextNode()) {
                        const p = n.parentElement;
                        if (!p || !n.textContent.trim()) continue;
                        if (p.closest('#aether-overlay-root, script, style, noscript')) continue;
                        if (!p.getClientRects().length) continue;              // hidden
                        if (inPopup(p)) continue;
                        parts.push(n.textContent);
                    }
                    return parts.join(' ').replace(/\\s+/g, ' ').toLowerCase().includes(want);
                }
                """, title);
            return Boolean.TRUE.equals(r);
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Live values of the visible text fields and native selects, as "label = value"
     * (e.g. "Group = vinam.test"). Empty fields are skipped; password / card fields are
     * redacted. Read straight from the DOM, so it reflects what is filled RIGHT NOW. Never throws.
     */
    public List<String> liveFieldValues(Page page) {
        try {
            String json = (String) page.evaluate("""
                (() => {
                    const clean = s => (s || '').replace(/\\s+/g, ' ').trim();
                    const SKIP = ['hidden','button','submit','reset','image','checkbox','radio','file'];
                    const out = [];
                    for (const el of document.querySelectorAll('input, textarea, select')) {
                        if (out.length >= 30) break;
                        if (el.closest('#aether-overlay-root')) continue;
                        const type = (el.getAttribute('type') || '').toLowerCase();
                        if (SKIP.includes(type) || !el.getClientRects().length) continue;
                        let v = el.tagName === 'SELECT'
                            ? clean(el.selectedOptions && el.selectedOptions[0] ? el.selectedOptions[0].text : el.value)
                            : clean(el.value);
                        if (!v) continue;
                        const ac = (el.getAttribute('autocomplete') || '').toLowerCase();
                        const id = ((el.name || '') + ' ' + (el.id || '')).toLowerCase();
                        if (type === 'password' || ac.startsWith('cc-') || /card|cvv|cvc/.test(id)) v = '[REDACTED]';
                        const label = clean(el.labels && el.labels.length ? el.labels[0].innerText : '')
                            || clean(el.getAttribute('aria-label')) || clean(el.placeholder)
                            || clean(el.name) || clean(el.id) || el.tagName.toLowerCase();
                        out.push(label.substring(0, 50) + ' = ' + v.substring(0, 80));
                    }
                    return JSON.stringify(out);
                })()
                """);
            List<String> out = new ArrayList<>();
            mapper.readTree(json).forEach(n -> out.add(n.asText()));
            return out;
        } catch (Exception e) {
            return List.of();
        }
    }

    /**
     * Checked options read straight from the DOM, as "Group = Option" (e.g. "Spring Boot = 4.0.11",
     * "Language = Java"): native radios/checkboxes and ARIA radio/checkbox/switch controls with
     * aria-checked="true". The group name comes from the fieldset legend, the radiogroup's label,
     * or the nearest short label-like sibling of an ancestor (start.spring.io's "Spring Boot" label).
     * Never throws; empty when nothing is checked.
     */
    public List<String> liveSelections(Page page) {
        try {
            String json = (String) page.evaluate("""
                (() => {
                    const clean = s => (s || '').replace(/\\s+/g, ' ').trim();
                    const vis = n => !!n && n.getClientRects().length > 0;
                    const shortText = n => { const t = clean(n.innerText);
                        return t && t.length <= 40 && !n.querySelector('input,select,textarea,[role="radio"],[role="checkbox"]') ? t : ''; };
                    function groupName(el) {
                        const fs = el.closest('fieldset');
                        if (fs) { const lg = fs.querySelector('legend'); if (lg && clean(lg.innerText)) return clean(lg.innerText); }
                        const rg = el.closest('[role="radiogroup"],[role="group"]');
                        if (rg) {
                            const al = clean(rg.getAttribute('aria-label'));
                            if (al) return al;
                            const lb = rg.getAttribute('aria-labelledby');
                            const ln = lb && document.getElementById(lb.split(' ')[0]);
                            if (ln && clean(ln.innerText)) return clean(ln.innerText);
                        }
                        let n = el;
                        for (let i = 0; i < 6 && n && n !== document.body; i++, n = n.parentElement) {
                            const prev = n.previousElementSibling;
                            if (prev) { const t = shortText(prev); if (t) return t; }
                        }
                        return '';
                    }
                    const out = [];
                    const push = (el, labelEl, option) => {
                        if (out.length >= 40 || el.closest('#aether-overlay-root')) return;
                        if (!vis(el) && !vis(labelEl)) return;
                        option = clean(option).substring(0, 60);
                        if (!option) return;
                        const g = groupName(el).substring(0, 40);
                        const entry = g && g.toLowerCase() !== option.toLowerCase() ? g + ' = ' + option : option;
                        if (!out.includes(entry)) out.push(entry);
                    };
                    for (const el of document.querySelectorAll('input[type="radio"]:checked, input[type="checkbox"]:checked')) {
                        const lab = (el.labels && el.labels[0]) || el.closest('label');
                        push(el, lab, (lab && lab.innerText) || el.getAttribute('aria-label') || el.value);
                    }
                    for (const el of document.querySelectorAll(
                            '[role="radio"][aria-checked="true"],[role="checkbox"][aria-checked="true"],[role="switch"][aria-checked="true"]')) {
                        push(el, el, el.getAttribute('aria-label') || el.innerText);
                    }
                    return JSON.stringify(out);
                })()
                """);
            List<String> out = new ArrayList<>();
            mapper.readTree(json).forEach(n -> out.add(n.asText()));
            return out;
        } catch (Exception e) {
            return List.of();
        }
    }

    private String nullToEmpty(String s) {
        return s == null ? "" : s;
    }
}