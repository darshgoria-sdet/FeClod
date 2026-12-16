package com.jar.flowcapture.autonomous;

import com.jar.flowcapture.appium.AppiumSessionService;
import com.jar.flowcapture.capture.CandidateLocator;
import com.jar.flowcapture.capture.ElementDescription;
import com.jar.flowcapture.capture.LocatorBy;
import com.jar.flowcapture.catalog.MethodCatalogService;
import com.jar.flowcapture.catalog.ReusableMethod;
import com.jar.flowcapture.config.FlowCaptureProperties;
import com.jar.flowcapture.reuse.LocatorIndexService;
import lombok.extern.slf4j.Slf4j;
import org.openqa.selenium.By;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Gets the app back to its home screen between batch cases, and proves it got there.
 *
 * Every drafted case begins "from the home screen". A case that starts anywhere else fails on
 * its first step, and the failure reads as a bug in the feature when it is really a leftover
 * from the case before — the worst kind of report, because it is believable. Restarting the
 * app usually fixes that, but "usually" is the problem: a restart can fail, the app can
 * restore its last screen, a dialog can sit on top. So the restart is checked, not assumed.
 *
 * The check is an anchor — something only the home screen shows. It comes from the target
 * repo's HomeScreenLocators.profileIcon (the same one RETURN_TO_HOME uses, so the batch and
 * the generated tests agree on what "home" means), or from configuration when the repo is not
 * there. With neither, the restart still happens, and the case says that where it started was
 * not checked rather than pretending it was.
 */
@Slf4j
@Service
public class HomeScreen {

    /**
     * Long enough for a cold start and a session restore on a real device. Fields rather than
     * constants so a test can turn them down.
     */
    long settleTimeoutMs = 20_000;
    long settlePollMs = 1_000;

    private final AppiumSessionService appium;
    private final LocatorIndexService locatorIndex;
    private final MethodCatalogService catalog;
    private final FlowCaptureProperties properties;

    public HomeScreen(AppiumSessionService appium, LocatorIndexService locatorIndex,
                      MethodCatalogService catalog, FlowCaptureProperties properties) {
        this.appium = appium;
        this.locatorIndex = locatorIndex;
        this.catalog = catalog;
        this.properties = properties;
    }

    public enum Status {
        /** The anchor is on screen. */
        AT_HOME,
        /** There is no anchor to look for, so nobody knows. */
        UNVERIFIED,
        /** Every way back was tried and the anchor never appeared. */
        NOT_REACHED
    }

    /** @param note what a person reading the batch should know; null when there is nothing to say */
    public record Arrival(Status status, String note) {
        /** Whether a case can sensibly start from here. */
        public boolean usable() {
            return status != Status.NOT_REACHED;
        }
    }

    /** @param name how the anchor is referred to in what people read */
    record Anchor(String name, List<By> locators) {}

    /**
     * Gets back to home: restart, then back presses, then one more restart.
     *
     * Each rung handles what the one before cannot. A restart clears almost everything. Back
     * presses handle an app that restores its last screen on launch, which a restart alone
     * walks straight back into. The second restart handles a back press that left the app —
     * on the home screen, back closes it.
     */
    public Arrival returnTo() {
        restart();
        Optional<Anchor> anchor = anchor();
        if (anchor.isEmpty()) {
            return new Arrival(Status.UNVERIFIED, "Not run: every case must start on the home feed, and there is "
                    + "no home-screen anchor to prove it. Clone the target repo (for "
                    + "HomeScreenLocators.profileIcon) or set flow-capture.autopilot.home-anchor.");
        }
        List<By> locators = anchor.get().locators();
        if (visible(locators)) return new Arrival(Status.AT_HOME, null);

        if (backUntilVisible(locators)) {
            return new Arrival(Status.AT_HOME, "The app reopened away from the home screen; pressing back got there.");
        }

        restart();
        if (visible(locators)) {
            return new Arrival(Status.AT_HOME, "It took a second restart to get back to the home screen.");
        }
        return new Arrival(Status.NOT_REACHED, "Not run: could not get back to the home screen. The app was "
                + "restarted, back was pressed up to " + AppiumSessionService.MAX_ATTEMPTS + " times, and it "
                + "was restarted again, and " + anchor.get().name() + " never appeared. Starting anyway would "
                + "have failed this case for a reason that has nothing to do with it.");
    }

    /**
     * Looks without touching anything — for the first case, where the phone is as the person
     * left it and restarting the app under them would be a surprise.
     */
    public Arrival check() {
        Optional<Anchor> anchor = anchor();
        if (anchor.isEmpty()) return new Arrival(Status.UNVERIFIED, "Not run: every case must start on the home "
                + "feed, and there is no home-screen anchor to prove it. Clone the target repo (for "
                + "HomeScreenLocators.profileIcon) or set flow-capture.autopilot.home-anchor.");
        if (visible(anchor.get().locators())) return new Arrival(Status.AT_HOME, null);
        return new Arrival(Status.NOT_REACHED, "This case did not start on the home screen ("
                + anchor.get().name() + " was not visible), so a failure on its first step may "
                + "be about where it started rather than about the feature.");
    }

    /**
     * The repo's own home-screen locator first, because it is human-verified and carries every
     * alternative the app uses; configuration only when the repo does not have it.
     */
    Optional<Anchor> anchor() {
        Optional<Anchor> fromRepo = fromRepo();
        if (fromRepo.isPresent()) return fromRepo;

        FlowCaptureProperties.Autopilot autopilot = properties.getAutopilot();
        String configured = autopilot == null ? null : autopilot.getHomeAnchor();
        if (configured == null || configured.isBlank()) return Optional.empty();
        List<By> locators = toBys(ElementDescription.candidates(autopilot.getHomeAnchorKind(), configured));
        return locators.isEmpty() ? Optional.empty()
                : Optional.of(new Anchor("the configured home anchor \"" + configured.trim() + "\"", locators));
    }

    private Optional<Anchor> fromRepo() {
        try {
            Optional<ReusableMethod> returnToHome = catalog.byKind(ReusableMethod.Kind.RETURN_TO_HOME.name());
            if (returnToHome.isEmpty()) return Optional.empty();
            String cls = returnToHome.get().getPresetLocatorClass();
            String field = returnToHome.get().getPresetLocatorField();
            var declared = locatorIndex.findDeclared(cls, field);
            if (declared.isEmpty()) {
                locatorIndex.refresh();
                declared = locatorIndex.findDeclared(cls, field);
            }
            return declared.map(d -> toBys(d.candidates()))
                    .filter(locators -> !locators.isEmpty())
                    .map(locators -> new Anchor(cls + "." + field, locators));
        } catch (Exception e) {
            // No repo at all, most likely. The configured fallback is still worth trying.
            log.debug("Home anchor not available from the target repo: {}", e.getMessage());
            return Optional.empty();
        }
    }

    private static List<By> toBys(List<CandidateLocator> candidates) {
        return candidates.stream().map(LocatorBy::toBy).filter(Objects::nonNull).toList();
    }

    private boolean visible(List<By> locators) {
        try {
            return appium.firstVisible(locators) != null;
        } catch (Exception e) {
            log.debug("Could not look for the home anchor: {}", e.getMessage());
            return false;
        }
    }

    private boolean backUntilVisible(List<By> locators) {
        try {
            return appium.navigateBackUntilAnyFound(locators) != null;
        } catch (Exception e) {
            log.debug("Back presses towards home failed: {}", e.getMessage());
            return false;
        }
    }

    private void restart() {
        try {
            // Closing the app is a native command; from inside a WebView it goes to chromedriver
            // and fails, leaving the next case on the web page the last one stopped in.
            if (appium.isInWebView()) appium.switchToNative();
            appium.closeApp();
            appium.openApp();
        } catch (Exception e) {
            // Not a reason to give up: the check that follows says whether it mattered.
            log.warn("Could not restart the app: {}", e.getMessage());
        }
        waitToSettle();
    }

    /**
     * Waits for the restarted app to stop changing before anything looks at it.
     *
     * Found by running a batch for real: a freshly opened app spends several seconds on a
     * splash and a session-restore spinner, and the agent — correctly — refuses to act on a
     * screen it cannot read, so every case after the first reported STUCK on a loading state.
     *
     * Settled means two reads in a row that match. The fallback is to carry on: a slow start
     * is a reason to wait longer, not to abandon the batch, and the anchor check that follows
     * says whether the wait was long enough.
     */
    private void waitToSettle() {
        String previous = null;
        long deadline = System.currentTimeMillis() + settleTimeoutMs;
        while (System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(settlePollMs);
                String now = appium.capturePageSource();
                if (now != null && now.equals(previous)) return;
                previous = now;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (Exception e) {
                log.debug("Page source unavailable while the app settles: {}", e.getMessage());
            }
        }
        log.warn("The app was still changing {}ms after restart — carrying on anyway", settleTimeoutMs);
    }
}
