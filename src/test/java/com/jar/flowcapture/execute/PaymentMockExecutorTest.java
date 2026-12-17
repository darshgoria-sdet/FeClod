package com.jar.flowcapture.execute;

import com.jar.flowcapture.appium.AppiumSessionService;
import com.jar.flowcapture.config.FlowCaptureProperties;
import com.jar.flowcapture.reuse.LocatorIndexService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.openqa.selenium.By;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** The payment mock, set the way ActionUtils.changePaymentStatus sets it, with the repo's locators. */
class PaymentMockExecutorTest {

    /** The fields changePaymentStatus uses, declared as the repo's DevLocators declares them. */
    private static final String DEV_LOCATORS = """
            package locaters.goldLocators;
            public class DevLocators {
                @AndroidFindBy(xpath = "//android.widget.TextView[@text=\\"Payment Mocking\\"]")
                private WebElement payment_Mocking;
                @AndroidFindBy(id = "com.aso_centric.jar.staging:id/apCheckBox")
                private WebElement ap_CheckBox;
                @AndroidFindBy(id = "com.aso_centric.jar.staging:id/mpCheckBox")
                private WebElement mp_CheckBox;
                @AndroidFindBy(xpath = "//android.widget.TextView[@text=\\"Mock Payment\\"]")
                private WebElement mock_Payment;
                @AndroidFindBy(xpath = "//android.widget.TextView[@text=\\"Open Dev Tools\\"]")
                private WebElement open_Dev_Tools;
                @AndroidFindBy(xpath = "//android.widget.TextView[@text=\\"Auto Payment Status\\"]/following-sibling::android.widget.EditText[1]")
                private WebElement autoPayPaymentDropdown;
                @AndroidFindBy(xpath = "//android.widget.TextView[@text=\\"Manual Payment Status\\"]/following-sibling::android.widget.EditText")
                private WebElement manual_pay_dropDown;
                @AndroidFindBy(id = "com.aso_centric.jar.staging:id/hamburger")
                private WebElement profileIconHamburger;
            }
            """;
    private static final String HOME_LOCATORS = """
            package locaters.goldLocators;
            public class HomeScreenLocators {
                @AndroidFindBy(xpath = "//android.widget.ImageView[@content-desc='ProfileIcon']")
                private WebElement profileIcon;
            }
            """;

    @TempDir
    Path repo;

    private final List<String> log = new ArrayList<>();
    private final Map<String, String> checked = new HashMap<>();
    private PaymentMockExecutor executor;
    private boolean devToolsMissing;
    private boolean profileNeverOpens;
    private boolean onlyTheRepoMenuMatches;

    @BeforeEach
    void setUp() throws IOException {
        Path dir = repo.resolve("src/main/Java/locaters/goldLocators");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("DevLocators.java"), DEV_LOCATORS);
        Files.writeString(dir.resolve("HomeScreenLocators.java"), HOME_LOCATORS);
        FlowCaptureProperties properties = new FlowCaptureProperties();
        properties.setTargetRepoPath(repo.toString());
        LocatorIndexService index = new LocatorIndexService(properties);
        index.refresh();

        AppiumSessionService phone = new AppiumSessionService(properties) {
            @Override
            public synchronized By findFirstVisible(List<By> locators, int timeoutSeconds) {
                if (locators.contains(PaymentMockExecutor.PROFILE_MENU)) {
                    if (profileNeverOpens) return null;
                    if (onlyTheRepoMenuMatches) return locators.get(1);
                }
                return locators.get(0);
            }

            @Override
            public synchronized By scrollUntilAnyFound(List<By> locators) {
                if (devToolsMissing && locators.get(0).toString().contains("Open Dev Tools")) return null;
                log.add("scroll to " + locators.get(0));
                return locators.get(0);
            }

            @Override
            public synchronized void clickResolved(By by) {
                log.add("tap " + by);
            }

            @Override
            public synchronized boolean waitForVisible(By by, int timeoutSeconds) {
                return true;
            }

            @Override
            public synchronized String attributeOf(By by, String attribute) {
                return checked.keySet().stream().anyMatch(by.toString()::contains) ? "true" : "false";
            }

            @Override
            public synchronized void scrollDown() {
                log.add("scroll down");
            }

            @Override
            public synchronized By navigateBackUntilAnyFound(List<By> locators) {
                log.add("back to " + locators.get(0));
                return locators.get(0);
            }
        };
        executor = new PaymentMockExecutor(phone, index) {
            @Override
            void pause(int seconds) {
            }
        };
    }

    private List<String> taps() {
        return log.stream().filter(l -> l.startsWith("tap ")).map(l -> l.substring(4)).toList();
    }

    @Test
    void walksDevToolsInTheSameOrderAsTheRepoMethod() {
        executor.apply("SUCCESS", "FAILED");

        List<String> taps = taps();
        assertEquals(11, taps.size(), taps.toString());
        assertTrue(taps.get(0).contains("ProfileIcon"));
        assertTrue(taps.get(1).contains("Back Button"), "the menu is found beside Back, not by its position");
        assertTrue(taps.get(2).contains("Open Dev Tools"));
        assertTrue(taps.get(3).contains("Payment Mocking"));
        assertTrue(taps.get(4).contains("Auto Payment Status"));
        assertEquals("By.xpath: //android.widget.TextView[@text='SUCCESS']", taps.get(5),
                "the option is found exactly as PaymentStatus.getXpath() finds it");
        assertTrue(taps.get(6).contains("apCheckBox"));
        assertTrue(taps.get(7).contains("Manual Payment Status"));
        assertEquals("By.xpath: //android.widget.TextView[@text='FAILED']", taps.get(8));
        assertTrue(taps.get(9).contains("mpCheckBox"));
        assertTrue(taps.get(10).contains("Mock Payment"));
        assertTrue(taps.stream().noneMatch(t -> t.contains("\\")), "no Java escapes reach the phone: " + taps);
        assertTrue(log.get(log.size() - 2).contains("Mock Payment"), "Mock Payment is what applies it");
        assertTrue(log.get(log.size() - 1).startsWith("back to") && log.get(log.size() - 1).contains("ProfileIcon"),
                "it ends on the home screen, where the case starts");
    }

    @Test
    void theRepoMenuLocatorIsTheBackup() {
        onlyTheRepoMenuMatches = true;
        executor.apply("SUCCESS", "SUCCESS");
        assertTrue(taps().get(1).contains("hamburger"), taps().toString());
    }

    @Test
    void aProfileThatNeverOpensStopsItBeforeAnyPayment() {
        profileNeverOpens = true;
        var thrown = assertThrows(IllegalArgumentException.class, () -> executor.apply("SUCCESS", "SUCCESS"));
        assertTrue(thrown.getMessage().contains("profile menu"), thrown.getMessage());
        assertEquals(1, taps().size(), "nothing after the profile icon is touched");
    }

    @Test
    void aBoxAlreadyTickedIsLeftAloneBecauseTappingItWouldSwitchTheMockOff() {
        checked.put("id/apCheckBox", "true");

        executor.apply("SUCCESS", "SUCCESS");

        assertTrue(taps().stream().noneMatch(t -> t.contains("apCheckBox")));
        assertTrue(taps().stream().anyMatch(t -> t.contains("mpCheckBox")));
    }

    @Test
    void onlyTheRepoStatusesAreAccepted() {
        var thrown = assertThrows(IllegalArgumentException.class, () -> executor.apply("SUCESS", "SUCCESS"));

        assertTrue(thrown.getMessage().contains("SUCESS"), thrown.getMessage());
        assertTrue(log.isEmpty(), "nothing is touched for a typo");
        assertEquals("PENDING", PaymentMockExecutor.status(" pending "));
    }

    @Test
    void aStepThatCannotBeFoundStopsItAndSaysWhich() {
        devToolsMissing = true;

        var thrown = assertThrows(IllegalArgumentException.class, () -> executor.apply("SUCCESS", "SUCCESS"));

        assertTrue(thrown.getMessage().contains("open_Dev_Tools"), thrown.getMessage());
        assertTrue(taps().stream().noneMatch(t -> t.contains("Mock Payment")));
    }

    @Test
    void aLocatorNobodyDeclaresIsNamedInsteadOfGuessed() {
        LocatorIndexService empty = new LocatorIndexService(new FlowCaptureProperties()) {
            @Override
            public java.util.Optional<DeclaredLocator> findDeclared(String className, String fieldName) {
                return java.util.Optional.empty();
            }
        };
        PaymentMockExecutor bare = new PaymentMockExecutor(null, empty);

        var thrown = assertThrows(IllegalArgumentException.class, () -> bare.apply("SUCCESS", "SUCCESS"));

        assertTrue(thrown.getMessage().contains("built-in locators"), thrown.getMessage());
    }
}
