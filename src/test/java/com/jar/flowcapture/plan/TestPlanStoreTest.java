package com.jar.flowcapture.plan;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class TestPlanStoreTest {

    @TempDir
    Path dir;

    private static TestPlan plan(String id, String createdAt) {
        TestPlan plan = new TestPlan();
        plan.setId(id);
        plan.setCreatedAt(createdAt);
        plan.setStatus(TestPlan.Status.READY);
        TestPlan.PlanCase c = new TestPlan.PlanCase();
        c.setId("C1");
        c.setName("BuyGold");
        c.getSteps().add("Tap Buy Gold");
        c.setPaymentMock(new TestPlan.PaymentMock("SUCCESS", "FAILED"));
        plan.getCases().add(c);
        return plan;
    }

    @Test
    void savedPlansComeBackWholeNewestFirst() {
        TestPlanStore store = new TestPlanStore(dir);
        store.save(plan("a1", "2026-12-15T10:00:00Z"));
        store.save(plan("b2", "2026-12-16T10:00:00Z"));

        assertEquals("FAILED", store.find("a1").orElseThrow().getCases().get(0).getPaymentMock().getManualPay());
        assertEquals("b2", store.all().get(0).getId());
        assertTrue(store.delete("a1"));
        assertTrue(store.find("a1").isEmpty());
    }

    @Test
    void anIdCannotReachOutsideThePlansFolder() {
        TestPlanStore store = new TestPlanStore(dir);

        assertTrue(store.find("../secrets").isEmpty());
        assertFalse(store.delete("../../x"));
    }
}
