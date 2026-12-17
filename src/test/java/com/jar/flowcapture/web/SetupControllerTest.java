package com.jar.flowcapture.web;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class SetupControllerTest {

    @Test
    void aPhoneWaitingForPermissionIsNotTheSameAsNoPhone() {
        assertEquals(true, SetupController.phoneFrom("List of devices attached\nZD1\tdevice\n").ok());
        assertTrue(SetupController.phoneFrom("List of devices attached\nZD1\tunauthorized\n").message().contains("Allow"));
        assertTrue(SetupController.phoneFrom("List of devices attached\n\n").message().contains("No phone"));
    }
}
