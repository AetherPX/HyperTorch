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
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import io.github.aetherpx.hyperostorch.TorchSettings;

final class TorchNode {
    private final TorchModule module;
    private AtomicReference<Map.Entry<String, String>> active = new AtomicReference<>();
    private String failedNode;
    private long failedAt;

    TorchNode(TorchModule module) {
        this.module = module;
    }

    // Also the lock for ordering Camera2 calls and sysfs writes across hot reload.
    AtomicReference<Map.Entry<String, String>> activeState() {
        return active;
    }

    void restoreActiveState(AtomicReference<Map.Entry<String, String>> state) {
        active = state;
    }

    boolean apply(String cameraId, int level, TorchSettings settings) {
        if (level <= 0) {
            return false;
        }
        Map.Entry<String, String> current = active.get();
        if (current != null && !current.getKey().equals(cameraId)) {
            return false;
        }
        // Keep using the same node until OFF, even if settings changed in the meantime.
        String path = current != null ? current.getValue() : settings.node();
        int brightness = settings.brightness(level);
        try {
            String node = new File(path).getCanonicalPath();
            if (!TorchSettings.isNodePath(node)) {
                throw new IOException("Brightness node resolves outside /sys");
            }
            write(node, brightness);
            if (current == null) {
                active.set(Map.entry(cameraId, node));
                module.log(Log.INFO, TorchModule.TAG, "Applied brightness " + brightness + " to " + node);
            }
            failedNode = null;
            return true;
        } catch (IOException | ErrnoException | SecurityException error) {
            warn(path, error);
            return false;
        }
    }

    void onTorchOff(String cameraId) {
        // Camera2 already turned it off. Writing LED_OFF to brightness detaches its kernel trigger.
        Map.Entry<String, String> current = active.get();
        if (current != null && cameraId.equals(current.getKey())) {
            active.set(null);
        }
    }

    private static void write(String path, int brightness) throws ErrnoException, IOException {
        byte[] value = Integer.toString(brightness).getBytes(StandardCharsets.US_ASCII);
        FileDescriptor fd = Os.open(path, OsConstants.O_WRONLY | OsConstants.O_CLOEXEC, 0);
        try {
            if (Os.write(fd, value, 0, value.length) != value.length) {
                throw new IOException("Incomplete sysfs write");
            }
        } finally {
            Os.close(fd);
        }
    }

    private void warn(String path, Exception error) {
        long now = SystemClock.elapsedRealtime();
        if (!path.equals(failedNode) || now - failedAt >= 10_000) {
            module.log(Log.WARN, TorchModule.TAG, "Cannot write brightness node " + path, error);
            failedNode = path;
            failedAt = now;
        }
    }
}
