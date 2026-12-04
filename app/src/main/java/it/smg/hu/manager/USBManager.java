package it.smg.hu.manager;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbManager;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import androidx.localbroadcastmanager.content.LocalBroadcastManager;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import it.smg.hu.R;
import it.smg.libs.common.Log;
import it.smg.libs.aasdk.usb.LibUsb;
import it.smg.libs.aasdk.usb.LibUsbDevice;


public class USBManager {

    private static final int ACC_REQ_GET_PROTOCOL = 51;
    private static final int ACC_REQ_SEND_STRING  = 52;
    private static final int ACC_REQ_START        = 53;
    private static final int AOAP_TRANSFER_TIMEOUT_MS = 3000;

    private static final String MANUFACTURER = "Android";
    private static final String MODEL = "Android Auto";
    private static final String DESC = "Android Auto";
    private static final String VERSION = "2.0.1";
    private static final String URI = "https://forum.xda-developers.com/t/honda-connect-android-system.3179549";
    private static final String SERIAL = "HU-AAAAAA001";

    public static final String ACTION_USB_PERMISSION =  "it.smg.hu.USB_PERMISSION";
    public static final String USB_DEVICE_ATTACHED =  "it.smg.hu.USB_DEVICE_ATTACHED";
    public static final String DETACH_AOAP_DEVICE = "it.smg.hu.DETACH_AOAP_DEVICE";
    public static final String ATTACH_AOAP_DEVICE = "it.smg.hu.ATTACH_AOAP_DEVICE";

    private static final String TAG = "USBManager";

    private final Context ctx_;
    private final UsbManager usbManager_;
    private final Object deviceLock_ = new Object();
    private final ExecutorService usbExecutor_;
    private final Handler mainHandler_;
    private volatile LibUsbDevice usbDevice_;
    private volatile UsbDevice lastDevice_;
    private int attachedDeviceId_ = -1;
    private int pendingPermissionDeviceId_ = -1;
    private Runnable permissionTimeoutRunnable_;
    private int aoapSourceDeviceId_ = -1;
    private int aoapOperationId_;
    private boolean aoapSwitching_;
    private int recoveryOperationId_;
    private boolean recoveryInProgress_;
    private int recoveryDeviceId_ = -1;
    private int failedNegotiationDeviceId_ = -1;
    private final UsbSessionTracker sessionTracker_ = new UsbSessionTracker();
    private final LocalBroadcastManager localBroadcastManager_;

    private static USBManager instance_;
    private LibUsb libUsb_;

    public static void init(Context ctx){
        instance_ = new USBManager(ctx);
    }

    public static USBManager instance(){
        return instance_;
    }

    private USBManager(Context ctx){
        ctx_ = ctx.getApplicationContext();
        usbManager_ = (UsbManager) ctx_.getSystemService(Context.USB_SERVICE);
        localBroadcastManager_ = LocalBroadcastManager.getInstance(ctx_);
        mainHandler_ = new Handler(Looper.getMainLooper());
        usbExecutor_ = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "ODA-USB-worker");
            thread.setDaemon(true);
            return thread;
        });
        LibUsb.init();
        libUsb_ = LibUsb.instance();
        ConnectionManager.init(ctx_);
    }

    public boolean checkDevice(UsbDevice device){
        handleUsbAttached(device);
        return checkAOAPDevice(device);
    }

    /**
     * Records a newly attached device without opening Android's permission UI.
     * Permission is requested only after the user presses the USB action on the
     * dashboard, avoiding the legacy UsbConfirmActivity/UsbPermissionActivity
     * overlap that force-stops the selected package.
     */
    public void onUsbDeviceDetected(UsbDevice device) {
        if (device == null) {
            return;
        }
        boolean isAoap = checkAOAPDevice(device);
        boolean isPhoneCandidate = isAoap || UsbAccessoryIds.maybeSupportsAoap(device);
        boolean usbErrorActive = isUsbErrorActive();
        boolean clearError = false;
        long now = SystemClock.elapsedRealtime();
        synchronized (deviceLock_) {
            if (recoveryInProgress_ || aoapSwitching_) {
                return;
            }
            if (sessionTracker_.isTransientResetAoap(device.getDeviceId(), isAoap, now)) {
                if (Log.isInfo()) Log.i(TAG, "Ignoring transient reset AOAP device " + device.getDeviceId());
                return;
            }
            if (usbErrorActive) {
                int lastDeviceId = lastDevice_ == null ? -1 : lastDevice_.getDeviceId();
                clearError = sessionTracker_.shouldClearUsbErrorOnAttach(
                        device.getDeviceId(), lastDeviceId, isPhoneCandidate, now);
                if (!clearError) {
                    // Preserve the visible error during a teardown reset or duplicate attach
                    // so RECUPERAR USB stays actionable without looping.
                    if (isPhoneCandidate) {
                        lastDevice_ = device;
                    }
                    return;
                }
            }
        }
        if (clearError) {
            if (Log.isInfo()) Log.i(TAG, "USB replug cleared error id=" + device.getDeviceId()
                    + " pid=0x" + Integer.toHexString(device.getProductId()));
            ConnectionManager.instance().prepareRetry("modeUSB",
                    ctx_.getString(R.string.connection_usb_detected));
        }
        if (usbManager_.hasPermission(device)) {
            handleUsbAttached(device);
            return;
        }
        if (!isAoap && !UsbAccessoryIds.maybeSupportsAoap(device)) {
            return;
        }
        ConnectionState state = ConnectionManager.instance().state();
        if (state == ConnectionState.PERMISSION_PENDING) {
            return;
        }
        synchronized (deviceLock_) {
            // A rescan of the node we are already waiting on must not downgrade the prompt.
            if (state == ConnectionState.USB_PERMISSION_NEEDED
                    && lastDevice_ != null && lastDevice_.getDeviceId() == device.getDeviceId()) {
                return;
            }
            lastDevice_ = device;
        }
        if (isAoap) {
            awaitPermission(device);
            return;
        }
        ConnectionManager.instance().transportAvailable("modeUSB",
                ctx_.getString(R.string.connection_usb_detected));
    }

    public void handleUsbAttached(UsbDevice device){
        if (device == null) {
            return;
        }
        if (Log.isInfo()) Log.i(TAG, "handleUsbAttached " + device);
        boolean aoapDevice = checkAOAPDevice(device);
        if (!aoapDevice && !UsbAccessoryIds.maybeSupportsAoap(device)) {
            // Storage sticks, hubs and the like share this port. Negotiating AOAP
            // with them can only fail, and recording one would displace the phone.
            if (Log.isInfo()) Log.i(TAG, "Skipping non-phone USB device " + device.getDeviceName());
            return;
        }
        synchronized (deviceLock_) {
            if (!aoapDevice && ((aoapSwitching_ && aoapSourceDeviceId_ != device.getDeviceId())
                    || (usbDevice_ != null && attachedDeviceId_ != device.getDeviceId()))) {
                if (Log.isInfo()) Log.i(TAG, "Ignoring unrelated USB device while Android Auto USB is active");
                return;
            }
            lastDevice_ = device;
        }

        boolean deviceHasPermission = usbManager_.hasPermission(device);
        if (Log.isInfo()) Log.i(TAG, "deviceHasPermission " + deviceHasPermission);
        if (!deviceHasPermission) {
            // Android may already be showing its own prompt for this attach; a second one breaks it.
            awaitPermission(device);
            return;
        }

        if (aoapDevice) {
            boolean alreadyAttached;
            boolean fresh;
            synchronized (deviceLock_) {
                alreadyAttached = attachedDeviceId_ == device.getDeviceId() && usbDevice_ != null;
                fresh = sessionTracker_.isFreshAoap(device.getDeviceId());
            }
            if (alreadyAttached) {
                return;
            }
            if (!fresh) {
                // AOAP inherited from a killed/previous process still holds the old TLS session.
                if (Log.isInfo()) Log.i(TAG, "Inherited AOAP device " + device.getDeviceId() + "; recovering to clear stale session");
                recoverConnection();
                return;
            }
            attachAoapDevice(device);
            return;
        }

        synchronized (deviceLock_) {
            if (aoapSwitching_ && aoapSourceDeviceId_ == device.getDeviceId()) {
                return;
            }
        }

        ConnectionManager.instance().transportAvailable("modeUSB", ctx_.getString(R.string.connection_usb_detected));
        beginAoapSwitch(device);
    }

    public void onUsbPermissionResult(UsbDevice device, boolean granted) {
        synchronized (deviceLock_) {
            if (device == null || pendingPermissionDeviceId_ == device.getDeviceId()) {
                clearPendingPermissionLocked();
            }
        }
        if (Log.isInfo()) Log.i(TAG, "USB permission result id="
                + (device == null ? "none" : String.valueOf(device.getDeviceId())) + " granted=" + granted);
        boolean pending = ConnectionManager.instance().state() == ConnectionState.PERMISSION_PENDING;
        if (device == null) {
            if (pending) {
                ConnectionManager.instance().failed("modeUSB", ctx_.getString(R.string.connection_usb_permission_device_error));
            }
            return;
        }
        if (findDeviceById(device.getDeviceId()) == null) {
            // A late answer for a node that already left must not replace the current state.
            if (pending) {
                ConnectionManager.instance().usbDeviceLost(ctx_.getString(R.string.connection_usb_disconnected));
            }
            return;
        }
        if (!granted) {
            ConnectionManager.instance().usbPermissionNeeded(ctx_.getString(R.string.connection_usb_permission_denied));
            return;
        }
        handleUsbAttached(device);
    }

    /** Only for the PERMITIR USB button, where no system prompt is on its way. */
    public synchronized void requestUsbAccess() {
        UsbDevice target = permissionCandidate();
        if (target == null) {
            recoverConnectionByUser();
        } else if (usbManager_.hasPermission(target)) {
            handleUsbAttached(target);
        } else {
            requestPermission(target);
        }
    }

    private UsbDevice permissionCandidate() {
        UsbDevice recorded;
        synchronized (deviceLock_) {
            recorded = lastDevice_;
        }
        UsbDevice current = recorded == null ? null : findDeviceById(recorded.getDeviceId());
        if (current != null && (checkAOAPDevice(current) || UsbAccessoryIds.maybeSupportsAoap(current))) {
            return current;
        }
        UsbDevice accessory = findAoapDevice();
        if (accessory != null) {
            return accessory;
        }
        for (UsbDevice device : attachedDevices()) {
            if (UsbAccessoryIds.maybeSupportsAoap(device)) {
                return device;
            }
        }
        return null;
    }

    private void awaitPermission(UsbDevice device) {
        synchronized (deviceLock_) {
            if (recoveryInProgress_ || aoapSwitching_ || pendingPermissionDeviceId_ == device.getDeviceId()) {
                return;
            }
            lastDevice_ = device;
        }
        if (Log.isInfo()) Log.i(TAG, "Waiting for USB access id=" + describe(device));
        ConnectionManager.instance().usbPermissionNeeded(ctx_.getString(R.string.home_permission_needed_detail));
    }

    /** Ends a bounded wait for the system prompt to grant access to a fresh accessory. */
    private void finishPermissionWait(int deviceId) {
        UsbDevice node = findDeviceById(deviceId);
        if (node == null) {
            if (Log.isInfo()) Log.i(TAG, "Accessory " + deviceId + " left while waiting for USB access");
            synchronized (deviceLock_) {
                lastDevice_ = null;
            }
            ConnectionManager.instance().usbDeviceLost(ctx_.getString(R.string.connection_usb_disconnected));
            localBroadcastManager_.sendBroadcast(new Intent(DETACH_AOAP_DEVICE));
        } else if (usbManager_.hasPermission(node)) {
            attachAoapDevice(node);
        } else {
            awaitPermission(node);
        }
    }

    private static String describe(UsbDevice device) {
        return device.getDeviceId() + " pid=0x" + Integer.toHexString(device.getProductId());
    }

    public void onUsbDetached(UsbDevice device) {
        if (device == null) {
            return;
        }

        boolean isAoap = checkAOAPDevice(device);
        long now = SystemClock.elapsedRealtime();
        boolean expectedAoapReenumeration = false;
        boolean activeDeviceDetached = false;
        synchronized (deviceLock_) {
            int deviceId = device.getDeviceId();
            if (pendingPermissionDeviceId_ == deviceId) {
                clearPendingPermissionLocked();
            }
            if (aoapSwitching_ && aoapSourceDeviceId_ == deviceId) {
                expectedAoapReenumeration = true;
                if (lastDevice_ != null && lastDevice_.getDeviceId() == deviceId) {
                    lastDevice_ = null;
                }
            } else if (recoveryInProgress_ && recoveryDeviceId_ == deviceId) {
                // Keep the in-progress recovery polling so a bus reset that causes
                // temporary re-enumeration does not abort recovery mid-flight.
                expectedAoapReenumeration = true;
                if (lastDevice_ != null && lastDevice_.getDeviceId() == deviceId) {
                    lastDevice_ = null;
                }
            } else if (sessionTracker_.isExpectedResetDetach(deviceId, isAoap, now)) {
                expectedAoapReenumeration = true;
                if (lastDevice_ != null && lastDevice_.getDeviceId() == deviceId) {
                    lastDevice_ = null;
                }
            } else if (attachedDeviceId_ == deviceId
                    || (lastDevice_ != null && lastDevice_.getDeviceId() == deviceId)) {
                invalidateAoapOperationLocked();
                invalidateRecoveryOperationLocked();
                sessionTracker_.clearFreshAoap();
                sessionTracker_.clearResetWindow();
                closeUsbDeviceLocked();
                lastDevice_ = null;
                activeDeviceDetached = true;
            }
        }

        if (expectedAoapReenumeration) {
            if (Log.isInfo()) Log.i(TAG, "USB source detached while waiting for AOAP re-enumeration id=" + describe(device));
            return;
        }
        if (Log.isInfo()) Log.i(TAG, "USB detach id=" + describe(device) + " active=" + activeDeviceDetached);
        if (activeDeviceDetached) {
            ConnectionManager.instance().usbDeviceLost(ctx_.getString(R.string.connection_usb_disconnected));
            localBroadcastManager_.sendBroadcast(new Intent(DETACH_AOAP_DEVICE));
        }
    }

    private void requestPermission(UsbDevice device) {
        int deviceId = device.getDeviceId();
        final Runnable[] timeoutHolder = new Runnable[1];
        final Runnable timeoutTask = () -> onUsbPermissionTimeout(deviceId, timeoutHolder[0]);
        timeoutHolder[0] = timeoutTask;
        synchronized (deviceLock_) {
            if (pendingPermissionDeviceId_ == deviceId) {
                return;
            }
            clearPendingPermissionLocked();
            pendingPermissionDeviceId_ = deviceId;
            permissionTimeoutRunnable_ = timeoutTask;
            // Lets a detach of this node be recognised while the prompt is open.
            lastDevice_ = device;
            mainHandler_.postDelayed(timeoutTask, UsbRetryPolicy.PERMISSION_TIMEOUT_MS);
        }

        if (Log.isDebug()) Log.d(TAG, "Request permission for USB device " + deviceId);
        Intent permissionIntent = new Intent(ctx_, UsbReceiver.class);
        permissionIntent.setAction(ACTION_USB_PERMISSION);
        PendingIntent pendingIntent = PendingIntent.getBroadcast(ctx_, deviceId, permissionIntent,
                PendingIntent.FLAG_ONE_SHOT);
        ConnectionManager.instance().permissionPending(ctx_.getString(R.string.connection_usb_permission));
        try {
            usbManager_.requestPermission(device, pendingIntent);
        } catch (RuntimeException error) {
            synchronized (deviceLock_) {
                if (pendingPermissionDeviceId_ == deviceId && permissionTimeoutRunnable_ == timeoutTask) {
                    clearPendingPermissionLocked();
                }
            }
            Log.e(TAG, "Unable to request USB permission", error);
            ConnectionManager.instance().failed("modeUSB", ctx_.getString(R.string.connection_usb_permission_device_error));
        }
    }

    private void onUsbPermissionTimeout(int deviceId, Runnable expectedTask) {
        synchronized (deviceLock_) {
            if (pendingPermissionDeviceId_ != deviceId || permissionTimeoutRunnable_ != expectedTask) {
                return;
            }
            clearPendingPermissionLocked();
        }
        if (ConnectionManager.instance().state() != ConnectionState.PERMISSION_PENDING) {
            return;
        }
        UsbDevice current = findDeviceById(deviceId);
        if (current == null) {
            synchronized (deviceLock_) {
                if (lastDevice_ != null && lastDevice_.getDeviceId() == deviceId) {
                    lastDevice_ = null;
                }
            }
            if (Log.isWarn()) Log.w(TAG, "USB permission timed out and device left id=" + deviceId);
            ConnectionManager.instance().usbDeviceLost(ctx_.getString(R.string.connection_usb_disconnected));
            return;
        }
        if (usbManager_.hasPermission(current)) {
            if (Log.isInfo()) Log.i(TAG, "USB permission already granted on timeout id=" + deviceId);
            handleUsbAttached(current);
            return;
        }
        if (Log.isWarn()) Log.w(TAG, "USB permission timed out id=" + deviceId);
        ConnectionManager.instance().usbPermissionNeeded(ctx_.getString(R.string.home_permission_needed_detail));
    }

    private void clearPendingPermissionLocked() {
        pendingPermissionDeviceId_ = -1;
        if (permissionTimeoutRunnable_ != null) {
            mainHandler_.removeCallbacks(permissionTimeoutRunnable_);
            permissionTimeoutRunnable_ = null;
        }
    }

    private void beginAoapSwitch(UsbDevice device) {
        final int operationId;
        final int sourceDeviceId = device.getDeviceId();
        synchronized (deviceLock_) {
            if (aoapSwitching_ && aoapSourceDeviceId_ == sourceDeviceId) {
                return;
            }
            invalidateAoapOperationLocked();
            aoapSwitching_ = true;
            aoapSourceDeviceId_ = sourceDeviceId;
            operationId = aoapOperationId_;
        }

        ConnectionManager.instance().switchingToAoap(ctx_.getString(R.string.connection_usb_preparing));
        usbExecutor_.execute(() -> negotiateAoap(operationId, sourceDeviceId));
    }

    private void negotiateAoap(int operationId, int sourceDeviceId) {
        try {
            // Brief settle avoids UsbHostManager contention with native MirrorLink probes right after MTP attach.
            SystemClock.sleep(UsbRetryPolicy.MTP_SETTLE_MS);
            for (int attempt = 0; attempt < UsbRetryPolicy.NEGOTIATION_ATTEMPTS; attempt++) {
                if (!isAoapOperationCurrent(operationId)) {
                    return;
                }
                UsbDevice device = findDeviceById(sourceDeviceId);
                if (device == null) {
                    break;
                }
                if (checkAOAPDevice(device) || requestAOAP(device)) {
                    break;
                }
                if (attempt + 1 < UsbRetryPolicy.NEGOTIATION_ATTEMPTS) {
                    SystemClock.sleep(UsbRetryPolicy.negotiationDelayMs(attempt));
                }
            }
        } catch (Throwable error) {
            Log.e(TAG, "AOAP negotiation failed", error);
            mainHandler_.post(() -> {
                synchronized (deviceLock_) {
                    if (!isAoapOperationCurrentLocked(operationId)) {
                        return;
                    }
                    failedNegotiationDeviceId_ = sourceDeviceId;
                    invalidateAoapOperationLocked();
                }
                ConnectionManager.instance().failed("modeUSB", ctx_.getString(R.string.connection_usb_switch_error));
            });
            return;
        }
        scheduleAoapScan(operationId, 0, -1);
    }

    private void scheduleAoapScan(int operationId, int scanAttempt, int awaitedId) {
        if (!isAoapOperationCurrent(operationId)) {
            return;
        }
        mainHandler_.postDelayed(() -> scanForAoapDevice(operationId, scanAttempt, awaitedId),
                UsbRetryPolicy.reenumerationDelayMs(scanAttempt));
    }

    /** @param awaitedId fresh accessory seen without access yet, or -1 */
    private void scanForAoapDevice(int operationId, int scanAttempt, int awaitedId) {
        if (!isAoapOperationCurrent(operationId)) {
            return;
        }

        int waitingId = awaitedId;
        UsbDevice accessory = findAoapDevice();
        if (accessory != null) {
            boolean permitted = usbManager_.hasPermission(accessory);
            synchronized (deviceLock_) {
                if (!isAoapOperationCurrentLocked(operationId)) {
                    return;
                }
                // Marked even without access, so a later grant is not taken for an inherited session.
                sessionTracker_.markAoapFresh(accessory.getDeviceId());
                if (permitted) {
                    invalidateAoapOperationLocked();
                }
            }
            if (permitted) {
                if (Log.isInfo()) Log.i(TAG, "AOAP scan found accessory id=" + describe(accessory));
                handleUsbAttached(accessory);
                return;
            }
            waitingId = accessory.getDeviceId();
        }

        if (scanAttempt + 1 < UsbRetryPolicy.REENUMERATION_ATTEMPTS) {
            scheduleAoapScan(operationId, scanAttempt + 1, waitingId);
            return;
        }

        synchronized (deviceLock_) {
            if (!isAoapOperationCurrentLocked(operationId)) {
                return;
            }
            if (waitingId == -1) {
                failedNegotiationDeviceId_ = aoapSourceDeviceId_;
            }
            invalidateAoapOperationLocked();
        }
        if (waitingId != -1) {
            finishPermissionWait(waitingId);
            return;
        }
        if (Log.isInfo()) Log.i(TAG, "AOAP scan ended without an accessory");
        ConnectionManager.instance().failed("modeUSB", ctx_.getString(R.string.connection_usb_switch_error));
    }

    private void attachAoapDevice(UsbDevice device) {
        if (findDeviceById(device.getDeviceId()) == null) {
            ConnectionManager.instance().failed("modeUSB", ctx_.getString(R.string.connection_usb_unavailable));
            return;
        }
        LibUsbDevice attachedDevice;
        synchronized (deviceLock_) {
            if (attachedDeviceId_ == device.getDeviceId() && usbDevice_ != null) {
                return;
            }
            invalidateAoapOperationLocked();
            closeUsbDeviceLocked();
            lastDevice_ = device;
            clearPendingPermissionLocked();
            attachedDevice = libUsb_.createDevice(device, usbManager_);
        }

        if (attachedDevice == null || !attachedDevice.verifyUsable()) {
            if (attachedDevice != null) {
                attachedDevice.close();
            }
            ConnectionManager.instance().failed("modeUSB", ctx_.getString(R.string.connection_usb_switch_error));
            return;
        }

        boolean aborted;
        synchronized (deviceLock_) {
            aborted = recoveryInProgress_ || aoapSwitching_ || findDeviceById(device.getDeviceId()) == null;
            if (!aborted) {
                usbDevice_ = attachedDevice;
                attachedDeviceId_ = device.getDeviceId();
                failedNegotiationDeviceId_ = -1;
            }
        }
        if (aborted) {
            try {
                attachedDevice.close();
            } catch (Throwable error) {
                Log.w(TAG, "Error closing aborted AOAP device: " + error);
            }
            return;
        }
        ConnectionManager.instance().usbReady(ctx_.getString(R.string.connection_usb_ready));

        Intent aoapDeviceIntent = new Intent(ctx_, UsbReceiver.class);
        aoapDeviceIntent.setAction(ATTACH_AOAP_DEVICE);
        aoapDeviceIntent.putExtra(UsbManager.EXTRA_DEVICE, device);
        ctx_.sendBroadcast(aoapDeviceIntent);
        localBroadcastManager_.sendBroadcast(aoapDeviceIntent);
    }

    private Collection<UsbDevice> attachedDevices() {
        Map<String, UsbDevice> devices = usbManager_.getDeviceList();
        return devices != null ? devices.values() : Collections.emptyList();
    }

    private UsbDevice findDeviceById(int deviceId) {
        for (UsbDevice device : attachedDevices()) {
            if (device.getDeviceId() == deviceId) {
                return device;
            }
        }
        return null;
    }

    private UsbDevice findAoapDevice() {
        for (UsbDevice device : attachedDevices()) {
            if (checkAOAPDevice(device)) {
                return device;
            }
        }
        return null;
    }

    private UsbDevice findPermittedAoapDevice() {
        for (UsbDevice device : attachedDevices()) {
            if (usbManager_.hasPermission(device) && checkAOAPDevice(device)) {
                return device;
            }
        }
        return null;
    }

    private boolean isAoapOperationCurrent(int operationId) {
        synchronized (deviceLock_) {
            return isAoapOperationCurrentLocked(operationId);
        }
    }

    private boolean isAoapOperationCurrentLocked(int operationId) {
        return aoapSwitching_ && aoapOperationId_ == operationId;
    }

    private void invalidateAoapOperationLocked() {
        aoapOperationId_++;
        aoapSwitching_ = false;
        aoapSourceDeviceId_ = -1;
    }

    private boolean isRecoveryOperationCurrent(int operationId) {
        synchronized (deviceLock_) {
            return recoveryInProgress_ && recoveryOperationId_ == operationId;
        }
    }

    private void invalidateRecoveryOperationLocked() {
        recoveryOperationId_++;
        recoveryInProgress_ = false;
        recoveryDeviceId_ = -1;
    }

    private void closeUsbDeviceLocked() {
        LibUsbDevice device = usbDevice_;
        usbDevice_ = null;
        attachedDeviceId_ = -1;
        if (device == null) {
            return;
        }
        try {
            device.close();
        } catch (Throwable error) {
            Log.e(TAG, "Error closing stale USB device", error);
        }
    }

    /** Records the imminent bus reset triggered by AOAP teardown so expected detach events are ignored. */
    public void beginSessionReset(LibUsbDevice sessionDevice) {
        if (sessionDevice == null || sessionDevice.originalDevice() == null) {
            return;
        }
        long now = SystemClock.elapsedRealtime();
        synchronized (deviceLock_) {
            sessionTracker_.beginSessionReset(sessionDevice.originalDevice().getDeviceId(),
                    now, UsbRetryPolicy.SESSION_RESET_WINDOW_MS);
        }
    }

    /**
     * Discards a completed transport. Delayed scans create a fresh wrapper only
     * after Android has processed a possible reset-driven re-enumeration.
     */
    public void finishSession(LibUsbDevice sessionDevice) {
        finishSession(sessionDevice, false, false);
    }

    public void finishSession(LibUsbDevice sessionDevice, boolean keepErrorState) {
        finishSession(sessionDevice, keepErrorState, false);
    }

    public void finishSession(LibUsbDevice sessionDevice, boolean keepErrorState, boolean autoRecover) {
        if (sessionDevice == null) {
            return;
        }
        int oldDeviceId = sessionDevice.originalDevice() != null
                ? sessionDevice.originalDevice().getDeviceId() : -1;
        synchronized (deviceLock_) {
            if (usbDevice_ == sessionDevice) {
                closeUsbDeviceLocked();
                // Keep lastDevice_ on error so a subsequent physical cable unplug is still
                // matched by onUsbDetached() and clears ERROR back to IDLE.
                lastDevice_ = keepErrorState ? sessionDevice.originalDevice() : null;
                clearPendingPermissionLocked();
            }
        }
        if (autoRecover) {
            recoverAfterReset(oldDeviceId);
            return;
        }
        if (!keepErrorState) {
            ConnectionManager.instance().refresh();
            mainHandler_.postDelayed(this::rescanAttachedDevices, 1500L);
            mainHandler_.postDelayed(this::rescanAttachedDevices, 3000L);
        }
    }

    private synchronized void recoverAfterReset(int excludedDeviceId) {
        if (Log.isInfo()) Log.i(TAG, "recoverAfterReset excludedDeviceId=" + excludedDeviceId);
        ConnectionManager.instance().switchingToAoap(ctx_.getString(R.string.connection_usb_preparing));
        final int operationId;
        synchronized (deviceLock_) {
            invalidateAoapOperationLocked();
            invalidateRecoveryOperationLocked();
            closeUsbDeviceLocked();
            clearPendingPermissionLocked();
            recoveryInProgress_ = true;
            recoveryDeviceId_ = excludedDeviceId;
            operationId = recoveryOperationId_;
        }

        usbExecutor_.execute(() -> {
            try {
                pollPostResetRecovery(operationId, excludedDeviceId);
            } catch (Throwable error) {
                Log.e(TAG, "USB post-reset recovery failed", error);
                postIfRecoveryCurrent(operationId, () -> ConnectionManager.instance().failed("modeUSB",
                        ctx_.getString(R.string.connection_usb_unavailable)));
            }
        });
    }

    public synchronized boolean recoverConnection() {
        return startRecovery(false);
    }

    /** RECUPERAR USB: may open the access prompt and reset a port that failed to switch modes. */
    public synchronized boolean recoverConnectionByUser() {
        return startRecovery(true);
    }

    private boolean startRecovery(boolean userInitiated) {
        if (Log.isInfo()) Log.i(TAG, "recoverConnection userInitiated=" + userInitiated);
        // Publish the busy state before touching the device.  The dashboard
        // keeps its action disabled until a fresh AOAP accessory is attached.
        ConnectionManager.instance().switchingToAoap(ctx_.getString(R.string.connection_usb_preparing));
        final int operationId;
        synchronized (deviceLock_) {
            invalidateAoapOperationLocked();
            invalidateRecoveryOperationLocked();
            closeUsbDeviceLocked();
            clearPendingPermissionLocked();
            recoveryInProgress_ = true;
            operationId = recoveryOperationId_;
        }

        usbExecutor_.execute(() -> runRecovery(operationId, userInitiated));
        return true;
    }

    private void postIfRecoveryCurrent(final int operationId, Runnable action) {
        mainHandler_.post(() -> {
            synchronized (deviceLock_) {
                if (!recoveryInProgress_ || recoveryOperationId_ != operationId) {
                    return;
                }
                invalidateRecoveryOperationLocked();
            }
            action.run();
        });
    }

    private void resetUsbPort(UsbDevice device) {
        LibUsbDevice resetDevice = libUsb_.createDevice(device, usbManager_);
        if (resetDevice == null) {
            Log.w(TAG, "USB recovery reset: no handle for id=" + describe(device));
            return;
        }
        try {
            boolean opened = resetDevice.open();
            boolean reset = opened && resetDevice.reset();
            if (Log.isInfo()) Log.i(TAG, "USB recovery reset id=" + describe(device)
                    + " opened=" + opened + " reset=" + reset);
        } catch (Throwable error) {
            Log.w(TAG, "USB recovery reset failed: " + error);
        } finally {
            try {
                resetDevice.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private void runRecovery(final int operationId, final boolean userInitiated) {
        try {
            if (!isRecoveryOperationCurrent(operationId)) {
                return;
            }

            UsbDevice permittedAoap = null;
            UsbDevice permittedCandidate = null;
            UsbDevice unpermittedCandidate = null;

            for (UsbDevice device : attachedDevices()) {
                boolean isAoap = checkAOAPDevice(device);
                boolean isCandidate = isAoap || UsbAccessoryIds.maybeSupportsAoap(device);
                if (!isCandidate) {
                    continue;
                }
                if (usbManager_.hasPermission(device)) {
                    if (isAoap && permittedAoap == null) {
                        permittedAoap = device;
                    } else if (!isAoap && permittedCandidate == null) {
                        permittedCandidate = device;
                    }
                } else if (unpermittedCandidate == null) {
                    unpermittedCandidate = device;
                }
            }

            if (permittedAoap != null) {
                if (Log.isInfo()) Log.i(TAG, "recovery branch=reset-accessory id=" + describe(permittedAoap));
                synchronized (deviceLock_) {
                    if (!recoveryInProgress_ || recoveryOperationId_ != operationId) {
                        return;
                    }
                    recoveryDeviceId_ = permittedAoap.getDeviceId();
                    lastDevice_ = permittedAoap;
                    sessionTracker_.beginSessionReset(permittedAoap.getDeviceId(),
                            SystemClock.elapsedRealtime(), UsbRetryPolicy.SESSION_RESET_WINDOW_MS);
                }
                // Reset the USB bus with no claimed interface so the phone drops any wedged
                // accessory state without forcing the user to physically unplug the cable.
                resetUsbPort(permittedAoap);

                pollPostResetRecovery(operationId, permittedAoap.getDeviceId());
                return;
            } else if (permittedCandidate != null) {
                SystemClock.sleep(UsbRetryPolicy.MTP_SETTLE_MS);
                if (!isRecoveryOperationCurrent(operationId)) {
                    return;
                }
                UsbDevice target = permittedCandidate;
                boolean resetFirst = false;
                synchronized (deviceLock_) {
                    if (!recoveryInProgress_ || recoveryOperationId_ != operationId) {
                        return;
                    }
                    // One reset per tap, and only for the node that already failed to switch.
                    if (userInitiated && failedNegotiationDeviceId_ == target.getDeviceId()) {
                        resetFirst = true;
                        failedNegotiationDeviceId_ = -1;
                        recoveryDeviceId_ = target.getDeviceId();
                        lastDevice_ = target;
                        sessionTracker_.beginSessionReset(target.getDeviceId(),
                                SystemClock.elapsedRealtime(), UsbRetryPolicy.SESSION_RESET_WINDOW_MS);
                    }
                }
                if (Log.isInfo()) Log.i(TAG, "recovery branch=switch id=" + describe(target) + " resetFirst=" + resetFirst);
                if (resetFirst) {
                    resetUsbPort(target);
                    pollPostResetRecovery(operationId, -1);
                    return;
                }
                postIfRecoveryCurrent(operationId, () -> handleUsbAttached(target));
                return;
            } else if (unpermittedCandidate != null) {
                UsbDevice target = unpermittedCandidate;
                if (Log.isInfo()) Log.i(TAG, "recovery branch=access id=" + describe(target));
                postIfRecoveryCurrent(operationId, userInitiated
                        ? () -> requestPermission(target)
                        : () -> awaitPermission(target));
                return;
            }

            // Device may be mid-reenumeration right after a reset; poll before failing.
            pollPostResetRecovery(operationId, -1);
        } catch (Throwable error) {
            Log.e(TAG, "USB recovery failed", error);
            postIfRecoveryCurrent(operationId, () -> ConnectionManager.instance().failed("modeUSB",
                    ctx_.getString(R.string.connection_usb_unavailable)));
        }
    }

    private void pollPostResetRecovery(final int operationId, final int excludedDeviceId) {
        int awaitedId = -1;
        for (int poll = 0; poll < UsbRetryPolicy.REENUMERATION_ATTEMPTS; poll++) {
            SystemClock.sleep(UsbRetryPolicy.reenumerationDelayMs(poll));
            if (!isRecoveryOperationCurrent(operationId)) {
                return;
            }

            for (UsbDevice device : attachedDevices()) {
                if (!checkAOAPDevice(device) && UsbAccessoryIds.maybeSupportsAoap(device)) {
                    SystemClock.sleep(UsbRetryPolicy.MTP_SETTLE_MS);
                    if (!isRecoveryOperationCurrent(operationId)) {
                        return;
                    }
                    UsbDevice settledTarget = findDeviceById(device.getDeviceId());
                    if (settledTarget == null) {
                        break;
                    }
                    if (Log.isInfo()) Log.i(TAG, "post-reset found phone id=" + describe(settledTarget));
                    postIfRecoveryCurrent(operationId, () -> handleUsbAttached(settledTarget));
                    return;
                }
            }

            UsbDevice postResetAoap = findPermittedAoapDevice();
            if (postResetAoap != null) {
                if (excludedDeviceId != -1 && postResetAoap.getDeviceId() == excludedDeviceId && poll < 3) {
                    continue;
                }
                // Wait briefly so 110ms transient AOAP nodes disappear before we attach.
                SystemClock.sleep(UsbRetryPolicy.POST_RESET_AOAP_STABILITY_MS);
                if (!isRecoveryOperationCurrent(operationId)) {
                    return;
                }
                UsbDevice stableAoap = findDeviceById(postResetAoap.getDeviceId());
                if (stableAoap == null || !checkAOAPDevice(stableAoap)) {
                    if (Log.isInfo()) Log.i(TAG, "Ignoring transient AOAP device during recovery; continuing poll");
                    continue;
                }
                UsbDeviceConnection probeConnection = usbManager_.openDevice(stableAoap);
                if (probeConnection == null) {
                    if (Log.isInfo()) Log.i(TAG, "AOAP candidate not yet usable during recovery; continuing poll");
                    continue;
                }
                probeConnection.close();
                synchronized (deviceLock_) {
                    sessionTracker_.markAoapFresh(stableAoap.getDeviceId());
                }
                if (Log.isInfo()) Log.i(TAG, "post-reset attaching accessory id=" + describe(stableAoap));
                postIfRecoveryCurrent(operationId, () -> attachAoapDevice(stableAoap));
                return;
            }

            UsbDevice unpermittedAoap = findAoapDevice();
            if (unpermittedAoap != null && !usbManager_.hasPermission(unpermittedAoap)
                    && (unpermittedAoap.getDeviceId() != excludedDeviceId || poll >= 3)) {
                SystemClock.sleep(UsbRetryPolicy.POST_RESET_AOAP_STABILITY_MS);
                if (!isRecoveryOperationCurrent(operationId)) {
                    return;
                }
                UsbDevice stableUnpermitted = findDeviceById(unpermittedAoap.getDeviceId());
                if (stableUnpermitted != null && checkAOAPDevice(stableUnpermitted)) {
                    synchronized (deviceLock_) {
                        sessionTracker_.markAoapFresh(stableUnpermitted.getDeviceId());
                    }
                    awaitedId = stableUnpermitted.getDeviceId();
                }
            }
        }

        if (awaitedId != -1) {
            final int waitingId = awaitedId;
            postIfRecoveryCurrent(operationId, () -> finishPermissionWait(waitingId));
            return;
        }
        postIfRecoveryCurrent(operationId, () -> ConnectionManager.instance().failed("modeUSB",
                ctx_.getString(R.string.connection_usb_unavailable)));
    }

    public LibUsbDevice aoapDevice(){
        return usbDevice_;
    }

    private static boolean isUsbErrorActive() {
        ConnectionManager cm = ConnectionManager.instance();
        return cm != null && cm.state() == ConnectionState.ERROR && "modeUSB".equals(cm.mode());
    }

    /** Recovers a missed attach broadcast without starting the Android Auto session. */
    public boolean rescanAttachedDevices() {
        UsbDevice recordedLastDevice;
        synchronized (deviceLock_) {
            if (recoveryInProgress_ || aoapSwitching_) {
                return false;
            }
            recordedLastDevice = lastDevice_;
        }
        if (isUsbErrorActive()) {
            return false;
        }
        UsbDevice accessory = findPermittedAoapDevice();
        if (accessory != null) {
            handleUsbAttached(accessory);
            return true;
        }

        UsbDevice previous = recordedLastDevice == null ? null : findDeviceById(recordedLastDevice.getDeviceId());
        if (previous != null && usbManager_.hasPermission(previous)) {
            handleUsbAttached(previous);
            return true;
        }

        UsbDevice onlyDevice = null;
        for (UsbDevice device : attachedDevices()) {
            if (!UsbAccessoryIds.isAoap(device.getVendorId(), device.getProductId())
                    && !UsbAccessoryIds.maybeSupportsAoap(device)) {
                continue;
            }
            if (onlyDevice != null) {
                return false;
            }
            onlyDevice = device;
        }
        if (onlyDevice != null) {
            onUsbDeviceDetected(onlyDevice);
            return true;
        }
        return false;
    }

    /** Opens the current accessory with bounded recovery; call only from a worker thread. */
    public LibUsbDevice openAoapDeviceWithRetry() {
        for (int attempt = 0; attempt < UsbRetryPolicy.NEGOTIATION_ATTEMPTS; attempt++) {
            LibUsbDevice device = aoapDevice();
            if (device != null) {
                try {
                    if (device.open()) {
                        return device;
                    }
                } catch (Throwable error) {
                    Log.e(TAG, "Error opening AOAP device", error);
                }
            }
            if (attempt + 1 < UsbRetryPolicy.NEGOTIATION_ATTEMPTS) {
                recoverConnection();
                SystemClock.sleep(UsbRetryPolicy.negotiationDelayMs(attempt));
            }
        }
        return null;
    }

    private boolean checkAOAPDevice(UsbDevice device){
        if (device != null && UsbAccessoryIds.isAoap(device.getVendorId(), device.getProductId())) {
            if (Log.isInfo()) Log.i(TAG, "Found aop device");
            return true;
        }
        if (Log.isInfo()) Log.i(TAG, "Device no aop");
        return false;
    }

    public List<LibUsbDevice> connectedDevices(){
        Collection<UsbDevice> devices = attachedDevices();
        if (!devices.isEmpty()) {
            List<LibUsbDevice> attachedDevices = new ArrayList<>();
            for(UsbDevice dev : devices){
                LibUsbDevice usbDevice = libUsb_.createDevice(dev, usbManager_);
                attachedDevices.add(usbDevice);
            }
            return attachedDevices;
        }
        return Collections.EMPTY_LIST;
    }

    public void searchForAoapDevice(){
        for(UsbDevice dev : attachedDevices()){
            if (checkAOAPDevice(dev)){
                handleUsbAttached(dev);
                return;
            }
        }
    }

    public boolean requestAOAP(UsbDevice device){
        UsbDeviceConnection usbConnection = usbManager_.openDevice(device);
        if (usbConnection != null){
            try {
                if (Log.isDebug()) Log.d(TAG, "switch to OAP");

                byte[] buffer = new byte[2];
                int len = usbConnection.controlTransfer(UsbConstants.USB_DIR_IN | UsbConstants.USB_TYPE_VENDOR, ACC_REQ_GET_PROTOCOL, 0, 0, buffer, 2, AOAP_TRANSFER_TIMEOUT_MS);
                if (len != 2) {
                    Log.e(TAG, "Error controlTransfer GET_PROTOCOL len: " + len);
                    return false;
                }
                int accVer = (buffer[1] << 8) | buffer[0];
                if (Log.isDebug()) Log.d(TAG, "accessory version: " + accVer);
                if (accVer < 1) {                                                  // If error or version too low...
                    Log.e(TAG, "No supported accessory");
                    return false;
                }

                if (Log.isDebug()) Log.d(TAG, "Send Manufacter " + MANUFACTURER);
                buffer = (MANUFACTURER + "\0").getBytes();
                len = usbConnection.controlTransfer(UsbConstants.USB_DIR_OUT | UsbConstants.USB_TYPE_VENDOR, ACC_REQ_SEND_STRING, 0, 0, buffer, buffer.length, AOAP_TRANSFER_TIMEOUT_MS);
                if (len != buffer.length) {
                    Log.e(TAG, "Error sending Manufacter, len= " + len + " expected= " + buffer.length);
                    return false;
                }

                if (Log.isDebug()) Log.d(TAG, "Send Model " + MODEL);
                buffer = (MODEL + "\0").getBytes();
                len = usbConnection.controlTransfer(UsbConstants.USB_DIR_OUT | UsbConstants.USB_TYPE_VENDOR, ACC_REQ_SEND_STRING, 0, 1, buffer, buffer.length, AOAP_TRANSFER_TIMEOUT_MS);
                if (len != buffer.length) {
                    Log.e(TAG, "Error sending Model, len= " + len + " expected= " + buffer.length);
                    return false;
                }

                if (Log.isDebug()) Log.d(TAG, "Send Desc " + DESC);
                buffer = (DESC + "\0").getBytes();
                len = usbConnection.controlTransfer(UsbConstants.USB_DIR_OUT | UsbConstants.USB_TYPE_VENDOR, ACC_REQ_SEND_STRING, 0, 2, buffer, buffer.length, AOAP_TRANSFER_TIMEOUT_MS);
                if (len != buffer.length) {
                    Log.e(TAG, "Error sending Desc, len= " + len + " expected= " + buffer.length);
                    return false;
                }

                if (Log.isDebug()) Log.d(TAG, "Send Version " + VERSION);
                buffer = (VERSION + "\0").getBytes();
                len = usbConnection.controlTransfer(UsbConstants.USB_DIR_OUT | UsbConstants.USB_TYPE_VENDOR, ACC_REQ_SEND_STRING, 0, 3, buffer, buffer.length, AOAP_TRANSFER_TIMEOUT_MS);
                if (len != buffer.length) {
                    Log.e(TAG, "Error sending Version, len= " + len + " expected= " + buffer.length);
                    return false;
                }

                if (Log.isDebug()) Log.d(TAG, "Send URI " + URI);
                buffer = (URI + "\0").getBytes();
                len = usbConnection.controlTransfer(UsbConstants.USB_DIR_OUT | UsbConstants.USB_TYPE_VENDOR, ACC_REQ_SEND_STRING, 0, 4, buffer, buffer.length, AOAP_TRANSFER_TIMEOUT_MS);
                if (len != buffer.length) {
                    Log.e(TAG, "Error sending Manufacter, len= " + len + " expected= " + buffer.length);
                    return false;
                }

                if (Log.isDebug()) Log.d(TAG, "Send Serial " + SERIAL);
                buffer = (SERIAL + "\0").getBytes();
                len = usbConnection.controlTransfer(UsbConstants.USB_DIR_OUT | UsbConstants.USB_TYPE_VENDOR, ACC_REQ_SEND_STRING, 0, 5, buffer, buffer.length, AOAP_TRANSFER_TIMEOUT_MS);
                if (len != buffer.length) {
                    Log.e(TAG, "Error sending Serial, len= " + len + " expected= " + buffer.length);
                    return false;
                }

                if (Log.isDebug()) Log.d(TAG, "Sending acc start");           // Send accessory start request. Device should re-enumerate as an accessory.
                len = usbConnection.controlTransfer(UsbConstants.USB_DIR_OUT | UsbConstants.USB_TYPE_VENDOR, ACC_REQ_START, 0, 0, null, 0, AOAP_TRANSFER_TIMEOUT_MS);
                if (len != 0) {
                    Log.e(TAG, "Error in accessory start request");
                    return false;
                }

                if (Log.isDebug()) Log.d(TAG, "switchOAP everything OK");
                return true;
            } catch (Exception error) {
                Log.e(TAG, "controlTransfer failed during AOAP negotiation", error);
                return false;
            } finally {
                if (Log.isDebug()) Log.d(TAG, "Closing connection");
                usbConnection.close();
            }
        }
        return false;
    }

}
