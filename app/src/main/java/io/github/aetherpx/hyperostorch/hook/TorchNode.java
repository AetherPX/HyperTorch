package io.github.aetherpx.hyperostorch.hook;

import android.os.SystemClock;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.util.Log;

import java.io.File;
import java.io.FileDescriptor;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import io.github.aetherpx.hyperostorch.TorchSettings;

final class TorchNode {
    private final TorchModule module;
    private AtomicReference<Map.Entry<String, String>> active = new AtomicReference<>();
    private AtomicReference<Integer> pendingBrightness = new AtomicReference<>();
    private Map<String, Integer> pendingOffs = new HashMap<>();
    private String failedNode;
    private long failedAt;

    TorchNode(TorchModule module) {
        this.module = module;
    }

    // Also the lock for ordering Camera2 calls and sysfs writes across hot reload.
    AtomicReference<Map.Entry<String, String>> activeState() {
        return active;
    }

    void saveReloadState(Map<String, Object> state) {
        state.put("activeNode", active);
        state.put("pendingBrightness", pendingBrightness);
        state.put("pendingOffs", pendingOffs);
    }

    @SuppressWarnings("unchecked")
    void restoreReloadState(Map<?, ?> state) {
        active = (AtomicReference<Map.Entry<String, String>>) state.get("activeNode");
        if (state.containsKey("pendingBrightness")) { // 1.1.0 only saved activeNode.
            pendingBrightness = (AtomicReference<Integer>) state.get("pendingBrightness");
            pendingOffs = (Map<String, Integer>) state.get("pendingOffs");
        }
    }

    @FunctionalInterface
    interface CameraCommand {
        void run() throws Throwable;
    }

    boolean turnOn(String cameraId, int level, TorchSettings settings, CameraCommand enable) throws Throwable {
        Map.Entry<String, String> current = active.get();
        if (settings == null || (current != null && !current.getKey().equals(cameraId))) {
            enable.run();
            onExplicitStrength(cameraId);
            return false;
        }
        // Keep using the same node until OFF, even if settings changed in the meantime.
        String path = current != null ? current.getValue() : settings.node();
        int brightness = settings.brightness(level);
        Path node;
        try {
            node = new File(path).getCanonicalFile().toPath();
            if (!TorchSettings.isNodePath(node.toString())) {
                throw new IOException("Brightness node resolves outside /sys");
            }
        } catch (IOException | SecurityException error) {
            warn(path, error);
            enable.run();
            return false;
        }

        QtiTorchChannel.Setting staged = null;
        if (QtiTorchChannel.matches(node)) {
            try {
                staged = QtiTorchChannel.stage(node, brightness, TorchNode::write);
            } catch (IOException | SecurityException error) {
                warn("Cannot stage QTI torch current at ", path, error);
            }
        }
        try {
            enable.run();
        } catch (Throwable error) {
            if (staged != null) {
                try {
                    staged.restore(TorchNode::write);
                } catch (IOException | SecurityException restoreError) {
                    module.log(Log.WARN, TorchModule.TAG, "Cannot restore torch current at " + path, restoreError);
                }
            }
            throw error;
        }

        if (current != null && pendingBrightness.get() != null) {
            pendingBrightness.set(brightness);
        }
        try {
            // The HAL may have programmed its own default current when it opened the gate.
            write(node, Integer.toString(brightness));
            if (current == null) {
                active.set(Map.entry(cameraId, node.toString()));
                pendingBrightness.set(brightness);
                String order = staged != null ? " (QTI current set before Camera2 ON)" : "";
                module.log(Log.INFO, TorchModule.TAG, "Applied brightness " + brightness + " to " + node + order);
            }
            return true;
        } catch (IOException | SecurityException error) {
            warn(path, error);
            return false;
        }
    }

    void onTorchOff(String cameraId) {
        // Camera2 already turned it off. Writing LED_OFF to brightness detaches its kernel trigger.
        Map.Entry<String, String> current = active.get();
        if (current != null && cameraId.equals(current.getKey())) {
            active.set(null);
            pendingBrightness.set(null);
            pendingOffs.merge(cameraId, 1, Integer::sum);
            module.log(Log.INFO, TorchModule.TAG, "Camera2 OFF for camera " + cameraId);
        }
    }

    void onExplicitStrength(String cameraId) {
        Map.Entry<String, String> current = active.get();
        if (current != null && cameraId.equals(current.getKey())) {
            pendingBrightness.set(null);
        }
    }

    void onCameraStatus(String cameraId, boolean enabled, boolean unavailable) {
        synchronized (active) {
            // Callbacks for earlier commands can still be queued when the caller turns the
            // torch on again. Wait for their OFF edges before consuming the newest ON.
            if (unavailable) {
                pendingOffs.remove(cameraId);
            } else if (pendingOffs.containsKey(cameraId)) {
                if (!enabled) {
                    pendingOffs.compute(cameraId, (id, count) -> count == 1 ? null : count - 1);
                }
                return;
            }
            Map.Entry<String, String> current = active.get();
            if (current == null || !cameraId.equals(current.getKey())) {
                return;
            }
            if (!enabled) {
                active.set(null);
                pendingBrightness.set(null);
                return;
            }
            // Camera2 may finish programming the hardware after setTorchMode returns. Only
            // confirm our own pending ON, with the latest slider value; never switch power here.
            Integer value = pendingBrightness.getAndSet(null);
            if (value != null) {
                try {
                    write(new File(current.getValue()).toPath(), value.toString());
                    module.log(Log.INFO, TorchModule.TAG, "Camera2 confirmed ON for camera " + cameraId
                            + ", reapplied brightness " + value);
                } catch (IOException | SecurityException error) {
                    warn(current.getValue(), error);
                }
            }
        }
    }

    private static void write(Path path, String text) throws IOException {
        byte[] value = text.getBytes(StandardCharsets.US_ASCII);
        try {
            FileDescriptor fd = Os.open(path.toString(), OsConstants.O_WRONLY | OsConstants.O_CLOEXEC, 0);
            try {
                if (Os.write(fd, value, 0, value.length) != value.length) {
                    throw new IOException("Incomplete sysfs write");
                }
            } finally {
                Os.close(fd);
            }
        } catch (ErrnoException error) {
            throw new IOException(error);
        }
    }

    private void warn(String path, Exception error) {
        warn("Cannot write brightness node ", path, error);
    }

    private void warn(String operation, String path, Exception error) {
        long now = SystemClock.elapsedRealtime();
        if (!path.equals(failedNode) || now - failedAt >= 10_000) {
            module.log(Log.WARN, TorchModule.TAG, operation + path, error);
            failedNode = path;
            failedAt = now;
        }
    }
}
