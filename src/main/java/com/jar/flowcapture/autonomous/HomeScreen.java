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
    /** For the feed to load again after a pull. */
    long refreshWaitMs = 4_000;
    /** A flag change reaches the app late, and how late varies. */
    long signTimeoutMs = 180_000;

    private static final int REFRESHES = 2;
    private static final int SCREENS_DOWN = 4;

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
        return returnTo(() -> false);
    }

    /** As {@link #returnTo()}, giving up between rungs (and while the app settles) once stopped. */
    public Arrival returnTo(java.util.function.BooleanSupplier stopped) {
        this.stopped = stopped;
        try {
            return climb(stopped);
        } finally {
            this.stopped = () -> false;
        }
    }

    /** Asked while waiting, so Stop does not sit out a 20-second settle. */
    private volatile java.util.function.BooleanSupplier stopped = () -> false;

    private static final Arrival STOPPED = new Arrival(Status.NOT_REACHED, "Stopped by hand.");

    private Arrival climb(java.util.function.BooleanSupplier stopped) {
        Optional<String> noPhone = connected();
        if (noPhone.isPresent()) return new Arrival(Status.NOT_REACHED, noPhone.get());
        restart();
        if (stopped.getAsBoolean()) return STOPPED;
        Optional<Anchor> anchor = anchor();
        if (anchor.isEmpty()) {
            return new Arrival(Status.UNVERIFIED, "Not run: every case must start on the home feed, and there is "
                    + "no home-screen anchor to prove it. Clone the target repo (for "
                    + "HomeScreenLocators.profileIcon) or set flow-capture.autopilot.home-anchor.");
        }
        List<By> locators = anchor.get().locators();
        if (visible(locators)) return new Arrival(Status.AT_HOME, null);
        if (stopped.getAsBoolean()) return STOPPED;

        if (backUntilVisible(locators)) {
            return new Arrival(Status.AT_HOME, "The app reopened away from the home screen; pressing back got there.");
        }

        if (stopped.getAsBoolean()) return STOPPED;
        restart();
        if (stopped.getAsBoolean()) return STOPPED;
        if (visible(locators)) {
            return new Arrival(Status.AT_HOME, "It took a second restart to get back to the home screen.");
        }
        // The phone can go while all this is tried, and then the home screen is not the news.
        noPhone = connected();
        if (noPhone.isPresent()) return new Arrival(Status.NOT_REACHED, noPhone.get());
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
        Optional<String> noPhone = connected();
        if (noPhone.isPresent()) return new Arrival(Status.NOT_REACHED, noPhone.get());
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
     * After a flag change: refreshes the feed twice, then, when it is known what the change
     * looks like, keeps refreshing (and now and then restarting) until the feed shows it.
     *
     * Call it at home, with the app already restarted.
     *
     * @param signs words the feed must show, all of them; empty when nobody said
     * @return null when the case may start, or why it may not
     */
    public String refreshAfterFlagChange(List<String> signs, java.util.function.BooleanSupplier stopped) {
        long started = System.currentTimeMillis();
        refresh(REFRESHES, stopped);
        for (int round = 1; !stopped.getAsBoolean(); round++) {
            List<String> missing = signs.stream().filter(s -> !feedShows(s, stopped)).toList();
            if (missing.isEmpty()) {
                if (!signs.isEmpty()) log.info("The feed shows {} {}s after the restart", signs, (System.currentTimeMillis() - started) / 1000);
                return null;
            }
            if (System.currentTimeMillis() - started >= signTimeoutMs) {
                return "Not run: the flags were changed, but after " + signTimeoutMs / 1000 + " seconds of refreshing the "
                        + "home feed still did not show \"" + String.join("\" and \"", missing) + "\".";
            }
            if (round % 3 == 0) {
                Arrival arrival = returnTo(stopped);
                if (arrival.status() != Status.AT_HOME) return arrival.note();
            }
            refresh(1, stopped);
        }
        return "Stopped by hand.";
    }

    private void refresh(int times, java.util.function.BooleanSupplier stopped) {
        for (int i = 0; i < times && !stopped.getAsBoolean(); i++) {
            try {
                // At the top of the feed, a swipe down is a pull to refresh.
                appium.scrollUp();
            } catch (Exception e) {
                log.warn("Could not refresh the home feed: {}", e.getMessage());
            }
            rest(refreshWaitMs);
        }
    }

    /** Looks down the feed, and goes back to the top whatever it found. */
    private boolean feedShows(String words, java.util.function.BooleanSupplier stopped) {
        int down = 0;
        try {
            while (true) {
                if (org.springframework.web.util.HtmlUtils.htmlUnescape(appium.capturePageSource()).contains(words)) return true;
                if (down == SCREENS_DOWN || stopped.getAsBoolean()) return false;
                appium.scrollDown();
                down++;
                rest(settlePollMs);
            }
        } catch (Exception e) {
            log.warn("Could not read the home feed: {}", e.getMessage());
            return false;
        } finally {
            for (; down > 0; down--) {
                try {
                    appium.scrollUp();
                } catch (Exception e) {
                    log.debug("Could not scroll back up: {}", e.getMessage());
                }
            }
        }
    }

    private static void rest(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Why there is no phone to look at, or empty when there is one (reconnecting if Appium dropped it). */
    private Optional<String> connected() {
        try {
            appium.ensureAlive();
            return Optional.empty();
        } catch (RuntimeException e) {
            return Optional.of("Not run: lost the connection to the phone, so where the app is could not be "
                    + "checked. " + e.getMessage());
        }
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
        while (System.currentTimeMillis() < deadline && !stopped.getAsBoolean()) {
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
