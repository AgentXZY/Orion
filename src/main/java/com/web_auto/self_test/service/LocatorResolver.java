package com.web_auto.self_test.service;

import org.springframework.stereotype.Service;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;

@Service
public class LocatorResolver {

    public Locator resolve(Page page, String uid) {
        if (uid == null || uid.isBlank()) {
            throw new IllegalArgumentException("UID cannot be null or blank.");
        }
        // Targets the element injected with our custom data-aether-id attribute
        return page.locator("[data-aether-id='" + uid + "']");
    }
}