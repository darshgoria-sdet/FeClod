package com.jar.flowcapture.execute;

import com.jar.flowcapture.appium.AppiumSessionService;
import com.jar.flowcapture.capture.LocatorBy;
import com.jar.flowcapture.reuse.LocatorIndexService;
import lombok.extern.slf4j.Slf4j;
import org.openqa.selenium.By;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Sets the staging payment mock on the phone, the way ActionUtils.changePaymentStatus does.
 *
 * With the mock on, a pay button goes straight to the result screen and no payment app opens,
 * which is what lets the autopilot run a case through to "payment successful" — or failed, or
 * pending — without anyone at the phone.
 *
 * Same steps, same order, and the repo's own locators (DevLocators, and HomeScreenLocators for
 * the way in and out), read from the target repo when it is there. If the Dev Tools screen
 * changes and the repo's locators are fixed, this follows. Without the repo, the copies in
 * builtin-locators are used. What it cannot follow is a
 * change to the steps themselves; that is the one place the two can drift, as with every
 * method UtilityExecutor re-implements.
 */
@Slf4j
@Service
public class PaymentMockExecutor {

    static final String DEV = "DevLocators";
    static final String HOME = "HomeScreenLocators";
    private static final int WAIT_SECONDS = 15;

    /**
     * The profile screen's menu icon, which has no name of its own: the next button after Back.
     *
     * Tried before the repo's profileIconHamburger. Measured on the phone over three fresh app
     * starts: the repo's first path matches only about 5 s after the profile opens and lands on
     * the profile photo (which opens the same page), its second never matches, and its third, an
     * index, matches a card on the home screen. This one matches as soon as the profile is open
     * and never on home.
     */
    static final By PROFILE_MENU = By.xpath("//android.view.View[@content-desc='Back Button']"
            + "/ancestor::android.view.View[@clickable='true'][1]"
            + "/following-sibling::android.view.View[@clickable='true'][1]");

    private final AppiumSessionService appium;
    private final LocatorIndexService index;

    public PaymentMockExecutor(AppiumSessionService appium, LocatorIndexService index) {
        this.appium = appium;
        this.index = index;
    }

    /**
     * @throws IllegalArgumentException naming the step that failed; the caller must not go on
     *         to tap a pay button, because without the mock that is a real payment attempt
     */
    public void apply(String autoPay, String manualPay) {
        String auto = status(autoPay);
        String manual = status(manualPay);
        log.info("Setting payment mock: autopay {}, manual {}", auto, manual);

        openProfileMenu();
        scrollTo(DEV, "open_Dev_Tools");
        tap(DEV, "open_Dev_Tools", "open Dev Tools");
        scrollTo(DEV, "payment_Mocking");
        tap(DEV, "payment_Mocking", "open Payment Mocking");

        tap(DEV, "autoPayPaymentDropdown", "open the autopay status list");
        tapStatus(auto);
        pause(2);
        tick(DEV, "ap_CheckBox", "autopay");

        appium.scrollDown();
        pause(1);
        tap(DEV, "manual_pay_dropDown", "open the manual payment status list");
        tapStatus(manual);
        pause(2);
        tick(DEV, "mp_CheckBox", "manual pay");

        appium.scrollDown();
        pause(1);
        scrollTo(DEV, "mock_Payment");
        tap(DEV, "mock_Payment", "apply the mock (Mock Payment)");

        if (appium.navigateBackUntilAnyFound(locators(HOME, "profileIcon")) == null) {
            throw new IllegalArgumentException("The payment mock is set, but the home screen did not come back "
                    + "after pressing back.");
        }
    }

    private void openProfileMenu() {
        List<By> menu = new ArrayList<>();
        menu.add(PROFILE_MENU);
        menu.addAll(locators(DEV, "profileIconHamburger"));

        tap(HOME, "profileIcon", "open the profile");
        By hit = appium.findFirstVisible(menu, WAIT_SECONDS);
        if (hit == null) {
            throw new IllegalArgumentException("Setting the payment mock failed: could not open the profile menu "
                    + "(no menu icon beside Back, and " + DEV + ".profileIconHamburger was not on screen).");
        }
        appium.clickResolved(hit);
    }

    /** The repo's PaymentStatus constants, nothing else: anything else is a typo, not a status. */
    static String status(String raw) {
        String s = raw == null ? "" : raw.trim().toUpperCase();
        if (!List.of("SUCCESS", "PENDING", "FAILED", "FAILURE").contains(s)) {
            throw new IllegalArgumentException("Not a payment status: \"" + raw + "\". Use SUCCESS, PENDING, FAILED or FAILURE.");
        }
        return s;
    }

    /** The dropdown options, located exactly as PaymentStatus.getXpath() locates them. */
    static By statusOption(String status) {
        return By.xpath("//android.widget.TextView[@text='" + status + "']");
    }

    private void tapStatus(String status) {
        By option = statusOption(status);
        if (!appium.waitForVisible(option, 10)) {
            throw new IllegalArgumentException("The status " + status + " did not appear in the payment mock list.");
        }
        appium.clickResolved(option);
    }

    private void tap(String className, String field, String what) {
        By hit = appium.findFirstVisible(locators(className, field), WAIT_SECONDS);
        if (hit == null) {
            throw new IllegalArgumentException("Setting the payment mock failed: could not " + what + " ("
                    + className + "." + field + " was not on screen).");
        }
        appium.clickResolved(hit);
    }

    private void scrollTo(String className, String field) {
        if (appium.scrollUntilAnyFound(locators(className, field)) == null) {
            throw new IllegalArgumentException("Setting the payment mock failed: scrolled and never found "
                    + className + "." + field + ".");
        }
    }

    /** Ticks a box only if it is not ticked: tapping a ticked one would switch the mock off. */
    private void tick(String className, String field, String what) {
        List<By> boxes = locators(className, field);
        By hit = appium.findFirstVisible(boxes, WAIT_SECONDS);
        if (hit == null) {
            throw new IllegalArgumentException("Setting the payment mock failed: the " + what + " checkbox was not on screen.");
        }
        if (!"true".equals(appium.attributeOf(hit, "checked"))) {
            appium.clickResolved(hit);
        }
    }

    private List<By> locators(String className, String field) {
        var declared = index.findDeclared(className, field).orElseThrow(() -> new IllegalArgumentException(
                "Setting the payment mock needs " + className + "." + field + ", which neither the FE repo "
                        + "nor this tool's built-in locators have."));
        List<By> all = declared.candidates().stream().map(LocatorBy::toBy).filter(Objects::nonNull).toList();
        if (all.isEmpty()) {
            throw new IllegalArgumentException(className + "." + field + " has no locator this tool can use.");
        }
        return all;
    }

    /** Overridable so tests do not sleep. */
    void pause(int seconds) {
        try {
            Thread.sleep(seconds * 1000L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while setting the payment mock", e);
        }
    }
}
