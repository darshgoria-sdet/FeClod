package com.jar.flowcapture.autonomous;

import com.jar.flowcapture.appium.AppiumSessionService;
import com.jar.flowcapture.capture.CandidateLocator;
import com.jar.flowcapture.capture.ElementDescription;
import com.jar.flowcapture.capture.ExistingLocatorRef;
import com.jar.flowcapture.catalog.MethodCatalogService;
import com.jar.flowcapture.config.FlowCaptureProperties;
import com.jar.flowcapture.reuse.LocatorIndexService;
import org.junit.jupiter.api.Test;
import org.openqa.selenium.By;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Getting back to the home screen between cases, and knowing whether it worked.
 *
 * Each test is one way a real device fails to be where the next case assumes.
 */
class HomeScreenTest {

    /** A phone that is either on the home screen or not, and says which when looked at. */
    static class HomeDevice extends AppiumSessionService {
        /** Set to stand for a phone that has gone away entirely. */
        volatile String gone;
        boolean leavesOnRestart;

        @Override
        public synchronized void ensureAlive() {
            if (gone != null) throw new IllegalStateException("Could not connect to the phone: " + gone);
        }

        boolean onHome;
        /** Where each restart lands, in order; once used up, restarts land on home. */
        final Deque<Boolean> restartLandsHome = new ArrayDeque<>();
        /** Whether pressing back from where the app is finds the home screen. */
        boolean backReachesHome;
        int restarts;
        int backSearches;
        final List<List<By>> lookedFor = new ArrayList<>();

        HomeDevice() {
            super(new FlowCaptureProperties());
        }

        boolean web;
        final List<String> calls = new ArrayList<>();

        @Override
        public boolean isInWebView() {
            return web;
        }

        @Override
        public synchronized void switchToNative() {
            calls.add("native");
            web = false;
        }

        @Override
        public synchronized void closeApp() {
            // Closing is a native command: from the WebView context it would go to chromedriver.
            if (web) throw new IllegalStateException("terminateApp is not a chromedriver command");
            calls.add("close");
            if (leavesOnRestart) gone = "unplugged";
            restarts++;
        }

        @Override
        public synchronized void openApp() {
            onHome = restartLandsHome.isEmpty() || restartLandsHome.poll();
        }

        @Override
        public synchronized String capturePageSource() {
            return "<settled/>";
        }

        @Override
        public synchronized By firstVisible(List<By> locators) {
            lookedFor.add(locators);
            return onHome ? locators.get(0) : null;
        }

        @Override
        public synchronized By navigateBackUntilAnyFound(List<By> locators) {
            backSearches++;
            if (backReachesHome) onHome = true;
            return onHome ? locators.get(0) : null;
        }
    }

    /** Holds HomeScreenLocators.profileIcon, or nothing, as the target repo would. */
    static class RepoIndex extends LocatorIndexService {
        boolean hasProfileIcon;

        RepoIndex() {
            super(new FlowCaptureProperties());
        }

        @Override
        public Optional<DeclaredLocator> findDeclared(String className, String fieldName) {
            if (!hasProfileIcon || !className.equals("HomeScreenLocators") || !fieldName.equals("profileIcon")) {
                return Optional.empty();
            }
            ExistingLocatorRef ref = new ExistingLocatorRef();
            ref.setLocatorsClassName(className);
            ref.setFieldName(fieldName);
            return Optional.of(new DeclaredLocator(ref, List.of(
                    new CandidateLocator(CandidateLocator.Strategy.CONTENT_DESC, "ProfileIcon", null),
                    new CandidateLocator(CandidateLocator.Strategy.CONTENT_DESC, "profile Icon", null))));
        }

        @Override
        public synchronized void refresh() {
        }
    }

    final HomeDevice device = new HomeDevice();
    final RepoIndex index = new RepoIndex();
    final FlowCaptureProperties properties = new FlowCaptureProperties();

    HomeScreen home() {
        HomeScreen home = new HomeScreen(device, index, new MethodCatalogService(), properties);
        home.settleTimeoutMs = 50;
        home.settlePollMs = 1;
        return home;
    }

    @Test
    void aRestartThatLandsOnHomeIsProvenAndSaysNothing() {
        index.hasProfileIcon = true;

        var arrival = home().returnTo();

        assertEquals(HomeScreen.Status.AT_HOME, arrival.status());
        assertNull(arrival.note());
        assertEquals(1, device.restarts);
        assertEquals(0, device.backSearches, "no back presses when the restart was enough");
    }

    @Test
    void theRepoAnchorIsLookedForWithEveryAlternativeItDeclares() {
        index.hasProfileIcon = true;

        home().returnTo();

        // Its content-desc differs between screens; checking only one would miss home.
        assertEquals(2, device.lookedFor.get(0).size());
    }

    @Test
    void anAppThatReopensOnItsLastScreenIsWalkedBackToHome() {
        index.hasProfileIcon = true;
        device.restartLandsHome.add(false);
        device.backReachesHome = true;

        var arrival = home().returnTo();

        assertEquals(HomeScreen.Status.AT_HOME, arrival.status());
        assertEquals(1, device.restarts);
        assertEquals(1, device.backSearches);
        assertTrue(arrival.note().contains("pressing back"), arrival.note());
    }

    @Test
    void backPressesThatDoNotFindHomeAreFollowedByASecondRestart() {
        // Back on the home screen closes the app, so the back search can end outside it.
        index.hasProfileIcon = true;
        device.restartLandsHome.add(false);
        device.restartLandsHome.add(true);

        var arrival = home().returnTo();

        assertEquals(HomeScreen.Status.AT_HOME, arrival.status());
        assertEquals(2, device.restarts);
        assertTrue(arrival.note().contains("second restart"), arrival.note());
    }

    @Test
    void whenNothingWorksItSaysSoAndWhatItTried() {
        index.hasProfileIcon = true;
        device.restartLandsHome.add(false);
        device.restartLandsHome.add(false);

        var arrival = home().returnTo();

        assertEquals(HomeScreen.Status.NOT_REACHED, arrival.status());
        assertFalse(arrival.usable());
        assertEquals(2, device.restarts, "restart, back, restart — then stop");
        assertTrue(arrival.note().contains("HomeScreenLocators.profileIcon never appeared"), arrival.note());
    }

    @Test
    void withoutTheRepoAConfiguredAnchorIsUsed() {
        properties.getAutopilot().setHomeAnchor("ProfileIcon");
        properties.getAutopilot().setHomeAnchorKind(ElementDescription.Kind.CONTENT_DESC);
        device.restartLandsHome.add(false);
        device.restartLandsHome.add(false);

        var arrival = home().returnTo();

        assertEquals(HomeScreen.Status.NOT_REACHED, arrival.status());
        assertTrue(arrival.note().contains("the configured home anchor \"ProfileIcon\""), arrival.note());
    }

    @Test
    void theRepoAnchorWinsOverConfiguration() {
        index.hasProfileIcon = true;
        properties.getAutopilot().setHomeAnchor("Something Else");

        home().returnTo();

        assertEquals(2, device.lookedFor.get(0).size(), "the repo's two alternatives, not the configured one");
    }

    @Test
    void withNoAnchorAtAllTheAppIsStillRestartedButNotCalledHome() {
        var arrival = home().returnTo();

        assertEquals(HomeScreen.Status.UNVERIFIED, arrival.status());
        assertEquals(1, device.restarts);
        assertTrue(arrival.note().contains("no home-screen anchor"), arrival.note());
        assertTrue(device.lookedFor.isEmpty());
    }

    @Test
    void checkingTheFirstCaseTouchesNothing() {
        index.hasProfileIcon = true;
        device.onHome = false;

        var arrival = home().check();

        assertEquals(HomeScreen.Status.NOT_REACHED, arrival.status());
        assertEquals(0, device.restarts);
        assertEquals(0, device.backSearches);
        assertTrue(arrival.note().contains("did not start on the home screen"), arrival.note());
    }

    @Test
    void aCaseLeftInsideAWebViewIsBroughtOutBeforeTheRestart() {
        index.hasProfileIcon = true;
        device.web = true;

        var arrival = home().returnTo();

        assertEquals(HomeScreen.Status.AT_HOME, arrival.status());
        assertEquals(List.of("native", "close"), device.calls);
    }

    @Test
    void noPhoneIsSaidAsNoPhoneNotAsAMissingHomeScreen() {
        index.hasProfileIcon = true;
        device.gone = "no device attached";

        var restart = home().returnTo();
        var look = home().check();

        assertEquals(HomeScreen.Status.NOT_REACHED, restart.status());
        assertTrue(restart.note().contains("lost the connection to the phone"), restart.note());
        assertEquals(0, device.restarts, "nothing to restart");
        assertTrue(look.note().contains("lost the connection to the phone"), look.note());
    }

    @Test
    void aPhoneLostOnTheWayBackIsNotReportedAsAMissingHomeScreen() {
        index.hasProfileIcon = true;
        device.leavesOnRestart = true;
        device.restartLandsHome.addAll(List.of(false, false));

        var arrival = home().returnTo();

        assertEquals(HomeScreen.Status.NOT_REACHED, arrival.status());
        assertTrue(arrival.note().contains("lost the connection to the phone"), arrival.note());
    }
}
