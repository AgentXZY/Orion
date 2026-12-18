package com.web_auto.self_test.model;

public class DomElement {

    private String uid; 
    private String tag;
    private String placeholder;
    private String type;
    private String text;
    private String role;
    private String ariaLabel;
    private String value;
    private boolean enabled;
    private String href;
    private boolean selected; // checked / aria-selected / "selected|active" class

    // Viewport-pixel center of the element (DOM: bounding rect; Mirage: bbox center)
    private Double centerX;
    private Double centerY;
    /** "dom" for DOM-captured elements, "mirage" for vision-detected ones. */
    private String source = "dom";
    /**
     * window.scrollY when centerX/centerY were captured (they are viewport coordinates
     * at that scroll position). Page-space Y = centerY + captureScrollY; null counts as 0.
     */
    private Double captureScrollY;

    public Double getCaptureScrollY() { return captureScrollY; }
    public void setCaptureScrollY(Double captureScrollY) { this.captureScrollY = captureScrollY; }

    /** The element's autocomplete attribute (used to detect password / card fields). */
    private String autocomplete;

    public DomElement() {}

    public String getAutocomplete() { return autocomplete; }
    public void setAutocomplete(String autocomplete) { this.autocomplete = autocomplete; }

    public Double getCenterX() { return centerX; }
    public void setCenterX(Double centerX) { this.centerX = centerX; }

    public Double getCenterY() { return centerY; }
    public void setCenterY(Double centerY) { this.centerY = centerY; }

    public String getSource() { return source; }
    public void setSource(String source) { this.source = source; }

    private boolean inPopup;   // inside an open dialog / dropdown / autocomplete list
    private boolean offscreen; // on the page but outside the viewport (needs scroll)

    public boolean isInPopup() { return inPopup; }
    public void setInPopup(boolean inPopup) { this.inPopup = inPopup; }

    public boolean isOffscreen() { return offscreen; }
    public void setOffscreen(boolean offscreen) { this.offscreen = offscreen; }

    public boolean isSelected() { return selected; }
    public void setSelected(boolean selected) { this.selected = selected; }

    public String getUid() { return uid; }
    public void setUid(String uid) { this.uid = uid; }

    public String getTag() { return tag; }
    public void setTag(String tag) { this.tag = tag; }

    public String getPlaceholder() { return placeholder; }
    public void setPlaceholder(String placeholder) { this.placeholder = placeholder; }

    public String getType() { return type; }
    public void setType(String type) { this.type = type; }

    public String getText() { return text; }
    public void setText(String text) { this.text = text; }

    public String getRole() { return role; }
    public void setRole(String role) { this.role = role; }

    public String getAriaLabel() { return ariaLabel; }
    public void setAriaLabel(String ariaLabel) { this.ariaLabel = ariaLabel; }

    public String getValue() { return value; }
    public void setValue(String value) { this.value = value; }

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }

    /** Opens a popup/modal/menu instead of acting itself (aria-haspopup, data-(bs-)toggle, href="#id"). */
    private boolean opensPopup;

    public boolean isOpensPopup() { return opensPopup; }
    public void setOpensPopup(boolean opensPopup) { this.opensPopup = opensPopup; }

    public String getHref() { return href; }
    public void setHref(String href) { this.href = href; }
}