package it.smg.hu.manager;

/** The single source for the dashboard button: visibility, label and click behaviour. */
public enum HomeAction {
    NONE,
    LOADING,
    START,
    RECOVER_USB,
    RETRY,
    ALLOW_USB;

    public static HomeAction of(ConnectionState state, String mode, boolean aoapReady) {
        switch (state) {
            case PERMISSION_PENDING:
            case AOAP_SWITCHING:
            case CONNECTING:
            case DISCONNECTING:
                return LOADING;
            case ACTIVE:
                return NONE;
            case USB_PERMISSION_NEEDED:
                return ALLOW_USB;
            case USB_LOST:
                return RECOVER_USB;
            case ERROR:
                return "modeWifi".equals(mode) ? RETRY : RECOVER_USB;
            case IDLE:
            case EXITED:
            default:
                if ("modeWifi".equals(mode)) {
                    return START;
                }
                return "modeUSB".equals(mode) && aoapReady ? START : RECOVER_USB;
        }
    }
}
