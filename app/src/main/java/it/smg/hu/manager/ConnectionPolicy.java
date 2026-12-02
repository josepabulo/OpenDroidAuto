package it.smg.hu.manager;

/** Pure connection policy so manual start and exit behavior can be tested without Android hardware. */
public final class ConnectionPolicy {
    private ConnectionState state = ConnectionState.IDLE;
    private String mode;
    private boolean autoStartPending;
    // Kept apart from the state: the rescan after a teardown overwrites EXITED.
    private boolean autoStartBlocked;
    private boolean sslRecoveryUsed;

    public ConnectionState state() {
        return state;
    }

    public String mode() {
        return mode;
    }

    public boolean isManualStartAllowed() {
        // A start request during permission, AOAP negotiation or native
        // teardown creates an overlapping session.  Only a prepared transport
        // (IDLE) or a deliberately stopped, still-prepared transport (EXITED)
        // may launch PlayerActivity.
        return state == ConnectionState.IDLE || state == ConnectionState.EXITED;
    }

    public boolean transportAvailable(String connectionMode) {
        if (state == ConnectionState.PERMISSION_PENDING
                || state == ConnectionState.AOAP_SWITCHING
                || state == ConnectionState.CONNECTING
                || state == ConnectionState.ACTIVE
                || state == ConnectionState.DISCONNECTING) {
            return false;
        }
        if (state == ConnectionState.ERROR) {
            // Preserve USB errors so RECUPERAR USB stays actionable; let a plugged-in USB phone clear a Wi-Fi error.
            if (!("modeUSB".equals(connectionMode) && !"modeUSB".equals(mode))) {
                return false;
            }
        }
        // USB stays authoritative while attached so Wi-Fi broadcasts cannot preempt wired AA.
        if ("modeWifi".equals(connectionMode) && "modeUSB".equals(mode) && state != ConnectionState.USB_LOST) {
            return false;
        }
        mode = connectionMode;
        state = ConnectionState.IDLE;
        return true;
    }

    public boolean usbReady() {
        if (state == ConnectionState.CONNECTING
                || state == ConnectionState.ACTIVE
                || state == ConnectionState.DISCONNECTING) {
            return false;
        }
        mode = "modeUSB";
        state = ConnectionState.IDLE;
        autoStartPending = !autoStartBlocked;
        return true;
    }

    /** True once per ready accessory; the caller must be able to open the player right now. */
    public boolean consumeAutoStart() {
        if (!autoStartPending || state != ConnectionState.IDLE || !"modeUSB".equals(mode)) {
            return false;
        }
        autoStartPending = false;
        return true;
    }

    /** INICIAR or RECUPERAR USB: the only gesture that lifts the block left by leaving Android Auto. */
    public void userRequestedStart() {
        autoStartBlocked = false;
        sslRecoveryUsed = false;
    }

    public void userRequestedPermission() {
        sslRecoveryUsed = false;
    }

    /** Bounded so a phone that keeps failing the handshake cannot loop with auto start. */
    public boolean claimSslRecovery() {
        if (sslRecoveryUsed) {
            return false;
        }
        sslRecoveryUsed = true;
        return true;
    }

    public boolean usbPermissionNeeded() {
        if (state == ConnectionState.CONNECTING
                || state == ConnectionState.ACTIVE
                || state == ConnectionState.DISCONNECTING) {
            return false;
        }
        autoStartPending = false;
        mode = "modeUSB";
        state = ConnectionState.USB_PERMISSION_NEEDED;
        return true;
    }

    /** Physical loss of the phone, never an expected re-enumeration. */
    public boolean usbDeviceLost() {
        sslRecoveryUsed = false;
        if (mode != null && !"modeUSB".equals(mode)) {
            return false;
        }
        if (state == ConnectionState.CONNECTING
                || state == ConnectionState.ACTIVE
                || state == ConnectionState.DISCONNECTING) {
            detached();
            return true;
        }
        autoStartPending = false;
        mode = "modeUSB";
        state = ConnectionState.USB_LOST;
        return true;
    }

    public void androidAutoQuit() {
        autoStartBlocked = true;
        detached();
    }

    public boolean prepareRetry(String connectionMode) {
        if (state != ConnectionState.ERROR) {
            return false;
        }
        sslRecoveryUsed = false;
        if (connectionMode != null && !connectionMode.isEmpty()) {
            mode = connectionMode;
        }
        state = ConnectionState.IDLE;
        return true;
    }

    public void permissionPending() {
        autoStartPending = false;
        mode = "modeUSB";
        state = ConnectionState.PERMISSION_PENDING;
    }

    public void switchingToAoap() {
        autoStartPending = false;
        mode = "modeUSB";
        state = ConnectionState.AOAP_SWITCHING;
    }

    public void connecting(String connectionMode) {
        autoStartPending = false;
        if (connectionMode != null) {
            mode = connectionMode;
        }
        state = ConnectionState.CONNECTING;
    }

    public void active() {
        state = ConnectionState.ACTIVE;
    }

    public void disconnecting() {
        autoStartPending = false;
        state = ConnectionState.DISCONNECTING;
    }

    public void userExited() {
        autoStartPending = false;
        autoStartBlocked = true;
        state = ConnectionState.EXITED;
    }

    public void detached() {
        autoStartPending = false;
        mode = null;
        state = ConnectionState.IDLE;
    }

    public void failed() {
        autoStartPending = false;
        state = ConnectionState.ERROR;
    }

    public void failed(String connectionMode) {
        if (connectionMode != null && !connectionMode.isEmpty()) {
            mode = connectionMode;
        }
        failed();
    }
}
