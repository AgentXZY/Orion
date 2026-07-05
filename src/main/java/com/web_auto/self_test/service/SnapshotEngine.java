package com.web_auto.self_test.service;

import java.util.List;
import java.util.Set;

import org.springframework.stereotype.Service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.microsoft.playwright.Page;
import com.web_auto.self_test.model.DomElement;

/**
 * Snapshot Engine - v2.0 Pro
 */
@Service
public class SnapshotEngine {

    private final ObjectMapper mapper = new ObjectMapper();

    private static final Set<String> STRUCTURAL_TAGS = Set.of(
        "body", "html", "main", "article", "section", 
        "header", "footer", "nav", "aside"
    );

    public List<DomElement> captureInteractiveElements(Page page) {
        try {
            String json = (String) page.evaluate("""
                (() => {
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

                    function isInViewport(el) {
                        const rect = el.getBoundingClientRect();
                        const vw = window.innerWidth || document.documentElement.clientWidth;
                        const vh = window.innerHeight || document.documentElement.clientHeight;
                        return !(rect.right < 0 || rect.bottom < 0 || 
                                 rect.left > vw || rect.top > vh);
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

                    function isSkipLink(el) {
                        const text = extractLabel(el).toLowerCase();
                        return (text.includes('skip') && text.includes('navigation')) ||
                               text.includes('skip to') ||
                               text.includes('skip to content') ||
                               text.includes('skip to main');
                    }

                    function shouldCapture(el) {
                        const tag = el.tagName.toLowerCase();

                        if (['body','html','main','article','section','header','footer','nav','aside'].includes(tag))
                            return false;

                        if (!isVisible(el)) return false;

                        if (!isInViewport(el)) return false;

                        if (el.dataset.aetherId && seenUids.has(el.dataset.aetherId)) 
                            return false;

                        if (isSkipLink(el)) return false;

                        const text = extractLabel(el);
                        const isInteractive = ['button','a','input','textarea','select','label','summary'].includes(tag);
                        const hasHandler = el.onclick || el.getAttribute('onclick') ||
                            el.getAttribute('data-action') || getComputedStyle(el).cursor === 'pointer';

                        if (!text && !isInteractive && !hasHandler) return false;

                        const directText = Array.from(el.childNodes)
                            .filter(n => n.nodeType === 3)
                            .map(n => n.textContent.trim())
                            .join(' ');
                        if (!text && directText.length === 0 && el.children.length > 0) 
                            return false;

                        return true;
                    }

                    function addElement(el) {
                        if (!el.dataset.aetherId) {
                            el.dataset.aetherId = crypto.randomUUID();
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
                            value: truncate(safeTrim(el.value), 40),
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

            System.out.println("📸 Captured " + elements.size() + " elements");
            return elements;

        } catch (Exception e) {
            throw new RuntimeException("SnapshotEngine failed: " + e.getMessage(), e);
        }
    }
}