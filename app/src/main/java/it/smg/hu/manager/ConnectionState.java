package it.smg.hu.manager;

public enum ConnectionState {
    IDLE,
    PERMISSION_PENDING,
    USB_PERMISSION_NEEDED,
    USB_LOST,
    AOAP_SWITCHING,
    CONNECTING,
    DISCONNECTING,
    ACTIVE,
    EXITED,
    ERROR
}
