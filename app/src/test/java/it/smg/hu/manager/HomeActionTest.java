package it.smg.hu.manager;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;

import org.junit.Test;

public class HomeActionTest {
    private static final String[] MODES = {null, "modeUSB", "modeWifi"};

    @Test
    public void everyRestingStateOffersAnAction() {
        for (ConnectionState state : ConnectionState.values()) {
            if (isLoading(state) || state == ConnectionState.ACTIVE) {
                continue;
            }
            for (String mode : MODES) {
                for (boolean aoapReady : new boolean[]{false, true}) {
                    HomeAction action = HomeAction.of(state, mode, aoapReady);
                    assertNotEquals(state + " " + mode, HomeAction.NONE, action);
                    assertNotEquals(state + " " + mode, HomeAction.LOADING, action);
                }
            }
        }
    }

    @Test
    public void loadingAndActiveStatesOfferNoCommand() {
        for (ConnectionState state : ConnectionState.values()) {
            if (isLoading(state)) {
                assertEquals(HomeAction.LOADING, HomeAction.of(state, "modeUSB", true));
            }
        }
        assertEquals(HomeAction.NONE, HomeAction.of(ConnectionState.ACTIVE, "modeUSB", true));
    }

    @Test
    public void startIsOfferedOnlyWhenATransportIsReady() {
        assertEquals(HomeAction.START, HomeAction.of(ConnectionState.IDLE, "modeUSB", true));
        assertEquals(HomeAction.START, HomeAction.of(ConnectionState.EXITED, "modeUSB", true));
        assertEquals(HomeAction.START, HomeAction.of(ConnectionState.IDLE, "modeWifi", false));
        assertEquals(HomeAction.RECOVER_USB, HomeAction.of(ConnectionState.IDLE, "modeUSB", false));
        assertEquals(HomeAction.RECOVER_USB, HomeAction.of(ConnectionState.EXITED, "modeUSB", false));
        assertEquals(HomeAction.RECOVER_USB, HomeAction.of(ConnectionState.IDLE, null, true));
    }

    @Test
    public void failureStatesOfferTheMatchingRecovery() {
        assertEquals(HomeAction.RECOVER_USB, HomeAction.of(ConnectionState.ERROR, "modeUSB", true));
        assertEquals(HomeAction.RECOVER_USB, HomeAction.of(ConnectionState.ERROR, null, false));
        assertEquals(HomeAction.RETRY, HomeAction.of(ConnectionState.ERROR, "modeWifi", false));
        assertEquals(HomeAction.RECOVER_USB, HomeAction.of(ConnectionState.USB_LOST, "modeUSB", false));
        assertEquals(HomeAction.ALLOW_USB,
                HomeAction.of(ConnectionState.USB_PERMISSION_NEEDED, "modeUSB", false));
    }

    private static boolean isLoading(ConnectionState state) {
        return state == ConnectionState.PERMISSION_PENDING || state == ConnectionState.AOAP_SWITCHING
                || state == ConnectionState.CONNECTING || state == ConnectionState.DISCONNECTING;
    }
}
