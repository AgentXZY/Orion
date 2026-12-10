package com.web_auto.self_test.service;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

import org.springframework.stereotype.Service;

import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.options.AriaRole;
import com.web_auto.self_test.model.DomElement;

@Service
public class LocatorResolver {

    public Locator resolve(Page page, String uid) {
        if (uid == null || uid.isBlank()) {
            throw new IllegalArgumentException("UID cannot be null or blank.");
        }
        // Targets the element injected with our custom data-aether-id attribute
        return page.locator("[data-aether-id='" + uid + "']");
    }

    /**
     * Finds an element by its visible text / accessible name when the executor
     * could not find it in the (capped) element list. Strategies run from most to
     * least specific; the first that yields exactly one visible element wins
     * (exact-name strategies accept the first of several). The match is tagged
     * with a fresh data-aether-id so the normal uid-based execution path works.
     *
     * @return the matched element (uid set), or null if nothing unique was found
     */
    public DomElement resolveByText(Page page, String text) {
        if (text == null || text.isBlank()) return null;
        String t = text.trim();

        record Strategy(Supplier<Locator> locator, boolean acceptFirstOfMany) {}
        List<Strategy> strategies = new ArrayList<>();
        for (AriaRole role : List.of(AriaRole.BUTTON, AriaRole.LINK, AriaRole.TEXTBOX,
                AriaRole.COMBOBOX, AriaRole.OPTION, AriaRole.TAB, AriaRole.MENUITEM)) {
            strategies.add(new Strategy(() -> page.getByRole(role,
                new Page.GetByRoleOptions().setName(t).setExact(true)), true));
        }
        strategies.add(new Strategy(() -> page.getByLabel(t, new Page.GetByLabelOptions().setExact(true)), true));
        strategies.add(new Strategy(() -> page.getByText(t, new Page.GetByTextOptions().setExact(true)), true));
        for (AriaRole role : List.of(AriaRole.BUTTON, AriaRole.LINK)) {
            strategies.add(new Strategy(() -> page.getByRole(role,
                new Page.GetByRoleOptions().setName(t)), false));
        }
        strategies.add(new Strategy(() -> page.getByPlaceholder(t), false));
        strategies.add(new Strategy(() -> page.getByText(t), false));

        for (Strategy s : strategies) {
            try {
                Locator visible = s.locator().get().filter(new Locator.FilterOptions().setVisible(true));
                int count = visible.count();
                if (count == 1 || (count > 1 && s.acceptFirstOfMany())) {
                    return tag(visible.first());
                }
            } catch (Exception ignored) {
                // strategy not applicable on this page — try the next one
            }
        }
        return null;
    }

    /** Gives the element a fresh data-aether-id and describes it as a DomElement. */
    private DomElement tag(Locator el) {
        String uid = UUID.randomUUID().toString();
        Object info = el.evaluate("""
            (el, uid) => {
                el.dataset.aetherId = uid;
                return [el.tagName.toLowerCase(), el.getAttribute('role') || '', el.type || '',
                        (el.innerText || el.getAttribute('aria-label') || el.placeholder || '').trim().substring(0, 80),
                        el.placeholder || ''];
            }
            """, uid);
        DomElement d = new DomElement();
        d.setUid(uid);
        if (info instanceof List<?> l && l.size() == 5) {
            d.setTag(String.valueOf(l.get(0)));
            d.setRole(String.valueOf(l.get(1)));
            d.setType(String.valueOf(l.get(2)));
            d.setText(String.valueOf(l.get(3)));
            d.setPlaceholder(String.valueOf(l.get(4)));
        }
        d.setEnabled(true);
        return d;
    }
}
