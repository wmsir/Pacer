package com.wmdb.license;

import java.util.Collections;
import java.util.EnumSet;
import java.util.Locale;
import java.util.Set;

/**
 * 产品版本与各版本的默认配额 / 功能。
 * <p>
 * 配额和功能是默认值，签发授权码时可以单独覆盖（例如给某个客户放宽实例数）。
 * 价格不在代码里体现，见 docs/PRICING.md。
 * </p>
 */
public enum Edition {

    COMMUNITY("社区版", 3, 10, EnumSet.noneOf(LicenseFeature.class)),
    PROFESSIONAL("专业版", 20, 100, EnumSet.of(
            LicenseFeature.AI_ASSISTANT,
            LicenseFeature.DATA_MASKING,
            LicenseFeature.CUSTOM_WORKFLOW,
            LicenseFeature.NOTIFICATIONS,
            LicenseFeature.AUDIT_EXPORT,
            LicenseFeature.AUTO_ROLLBACK,
            LicenseFeature.SCHEMA_COMPARE)),
    ENTERPRISE("企业版", -1, -1, EnumSet.allOf(LicenseFeature.class));

    /** -1 表示不限 */
    public static final int UNLIMITED = -1;

    private final String displayName;
    private final int defaultMaxInstances;
    private final int defaultMaxUsers;
    private final Set<LicenseFeature> defaultFeatures;

    Edition(String displayName, int defaultMaxInstances, int defaultMaxUsers, Set<LicenseFeature> defaultFeatures) {
        this.displayName = displayName;
        this.defaultMaxInstances = defaultMaxInstances;
        this.defaultMaxUsers = defaultMaxUsers;
        this.defaultFeatures = Collections.unmodifiableSet(defaultFeatures.isEmpty()
                ? EnumSet.noneOf(LicenseFeature.class) : EnumSet.copyOf(defaultFeatures));
    }

    public String getDisplayName() {
        return displayName;
    }

    public int getDefaultMaxInstances() {
        return defaultMaxInstances;
    }

    public int getDefaultMaxUsers() {
        return defaultMaxUsers;
    }

    public Set<LicenseFeature> getDefaultFeatures() {
        return defaultFeatures;
    }

    public static Edition parse(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("edition is required");
        }
        return Edition.valueOf(raw.trim().toUpperCase(Locale.ROOT));
    }
}
