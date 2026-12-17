package com.jar.flowcapture.unleash;

/**
 * How one flag must stand while a case runs.
 *
 * @param variant the variant everybody gets, or null to leave the split as it is
 * @param payload that variant's value, or null to leave it as it is
 * @param sign    words the home feed shows once the app has the change, or null when unknown
 */
public record FlagSetting(String name, boolean enabled, String variant, String payload, String sign) {

    public FlagSetting(String name, boolean enabled, String variant, String payload) {
        this(name, enabled, variant, payload, null);
    }

    public FlagSetting {
        name = name == null ? "" : name.trim();
        variant = !enabled || variant == null || variant.isBlank() ? null : variant.trim();
        payload = variant == null || payload == null || payload.isBlank() ? null : payload.trim();
        sign = sign == null || sign.isBlank() ? null : sign.trim();
        if (!name.matches("[A-Za-z0-9_.~-]{1,100}")) {
            throw new IllegalArgumentException("\"" + name + "\" is not a flag name. Use the exact name from Unleash.");
        }
    }

    public String describe() {
        return name + (enabled ? " ON" : " OFF") + (variant == null ? "" : ", variant " + variant)
                + (payload == null ? "" : " with its own value");
    }
}
