package com.jar.flowcapture.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.NestedConfigurationProperty;
import org.springframework.stereotype.Component;

@Data
@Component
@ConfigurationProperties(prefix = "flow-capture")
public class FlowCaptureProperties {

    private String targetRepoPath;

    /**
     * How to invoke Maven when running a generated test for real. Absolute by default
     * because the studio is usually launched from a desktop app rather than a login shell,
     * so "mvn" alone is often not on the PATH it inherits.
     */
    private String mavenPath = "mvn";

    /**
     * JAVA_HOME for a real test run, when the target repo needs a different JDK from the one
     * the studio runs on. It does here: the studio is pinned to JDK 21 because Lombok's
     * annotation processor does not support JDK 26, while Jar_Frontend_Automation compiles
     * with --release 22. Maven inherits this process's environment, so without this the run
     * fails at "Fatal error compiling ... target 22" before a single step executes.
     *
     * Left blank, JAVA_HOME is removed from the child's environment so Maven falls back to
     * the system default — which is the right answer whenever the studio's own pin is the
     * only thing in the way.
     */
    private String testJavaHome;

    @NestedConfigurationProperty
    private Appium appium = new Appium();

    @NestedConfigurationProperty
    private ScreenStream screenStream = new ScreenStream();

    @NestedConfigurationProperty
    private Bifrost bifrost = new Bifrost();

    @NestedConfigurationProperty
    private Autopilot autopilot = new Autopilot();

    @NestedConfigurationProperty
    private Figma figma = new Figma();
    private Unleash unleash = new Unleash();

    @Data
    public static class Appium {
        private String serverUrl;
        private String platformName;
        private String automationName;
        private String deviceName;
        /** Matches androidPackage in Jar_Frontend_Automation's config.properties — used by the openApp/closeApp quick actions. */
        private String androidPackage;
        /**
         * The chromedriver that matches the device's WebView, needed to switch into the
         * WEBVIEW context at all. Same capabilities as the target repo's DriverFactory, so a
         * WebView that the generated test can reach is one this tool can reach too.
         */
        private String chromedriverExecutable;
        private boolean ensureWebviewsHavePages = true;
        private boolean recreateChromeDriverSessions = true;

        /**
         * UiAutomator2 driver settings sent as appium:settings[...] capabilities.
         *
         * These decide what the page source even contains, so they are not a tuning detail —
         * they are the difference between a screen being automatable and not. On Jar's Rewards
         * screen the default settings produce 58 nodes with 5 texts (only the bottom nav);
         * allowInvisibleElements alone takes that to 110 nodes / 13 texts, and adding
         * enableMultiWindows reaches 140 nodes / 14 texts / 9 content-descs. Compose marks a
         * lot of real, tappable content as not-visible-to-accessibility, and without this the
         * ranker is choosing locators from a tree that is missing most of the screen.
         *
         * MUST be kept in step with DriverFactory in the target repo: a locator recorded
         * against a richer tree than the test run sees will pass here and fail there.
         */
        private java.util.Map<String, Object> settings = new java.util.LinkedHashMap<>();
    }

    @Data
    public static class ScreenStream {
        /** Only used by the slow Appium-screenshot fallback; the MJPEG mirror is not polled. */
        private long pollIntervalMs;

        /**
         * The UiAutomator2 server's own MJPEG broadcaster port ON THE DEVICE. It runs
         * independently of the WebDriver command queue, which is what makes it both far
         * faster and free of contention with element lookups.
         */
        private int deviceMjpegPort;

        /** Host port that deviceMjpegPort is adb-forwarded to. */
        private int hostMjpegPort;

        /** Set false to force the old screenshot-polling mirror, e.g. when debugging. */
        private boolean preferMjpeg;

        private String adbPath;
    }

    /**
     * Figma's REST API, for reading the designs a test plan is drafted from.
     *
     * A personal access token, read-only (File content: read). Never committed: set
     * FIGMA_TOKEN in the environment the studio is launched from.
     */
    @Data
    public static class Figma {
        private String token;
        private String baseUrl = "https://api.figma.com";
        /**
         * Each screen is a picture sent to the model. A 270x585 picture is about 200 tokens, so
         * a whole feature board (the Buy Gold redesign has 44 screens across two sections) is
         * affordable; past this the board is a whole product, not a feature.
         */
        private int maxScreens = 40;
        /** 0.75 of a 360-wide frame: the copy stays legible in the picture. */
        private double imageScale = 0.75;
    }

    /** The staging Unleash, reached with each person's own token. Both are set on the Setup page. */
    @Data
    public static class Unleash {
        /** Scheme and host only, e.g. https://unleash.example.com */
        private String url;
        private String token;
        /** The only environment ever read or changed. Production is refused whatever this says. */
        private String environment = "development";
    }

    @Data
    public static class Autopilot {
        /**
         * Something only the home screen shows, for proving a batch is back there between cases.
         *
         * Only a fallback: the anchor normally comes from the target repo's own
         * HomeScreenLocators.profileIcon, which is human-verified and carries every alternative
         * the app uses. This is for running without that repo — say, the profile icon's
         * content-desc. Blank means no fallback.
         */
        private String homeAnchor;
        /** How homeAnchor describes the element: TEXT, RESOURCE_ID or CONTENT_DESC. */
        private com.jar.flowcapture.capture.ElementDescription.Kind homeAnchorKind =
                com.jar.flowcapture.capture.ElementDescription.Kind.CONTENT_DESC;
    }

    @Data
    public static class Bifrost {
        private boolean enabled;
        private String baseUrl;
        private String apiKey;
        private String model;
        /** Asked first for simple steps when a run is set to save money; blank turns that off. */
        private String quickModel;
        /** What the key may spend a day, in dollars, to warn before a run that may not fit. 0 for no limit. */
        private double dailyBudget;
    }
}
