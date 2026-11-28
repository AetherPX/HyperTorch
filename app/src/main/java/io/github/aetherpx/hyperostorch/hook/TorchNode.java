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

import io.github.aetherpx.hyperostorch.TorchSettings;

final class TorchNode {
    private final TorchModule module;
    private String activeCamera;
    private String activeNode;
    private String failedNode;
    private long failedAt;

    TorchNode(TorchModule module) {
        this.module = module;
    }

    // Called under the same lock as CameraManager.setTorchMode.
    boolean apply(String cameraId, int level, TorchSettings settings) {
        if (activeCamera != null && !activeCamera.equals(cameraId)) {
            return false;
        }
        // Keep using the same node until OFF, even if settings changed in the meantime.
        String path = activeNode != null ? activeNode : settings.node();
        int brightness = settings.brightness(level);
        try {
            String node = new File(path).getCanonicalPath();
            if (!TorchSettings.isNodePath(node)) {
                throw new IOException("Brightness node resolves outside /sys");
            }
            write(node, brightness);
            if (activeNode == null) {
                module.log(Log.INFO, TorchModule.TAG, "Applied brightness " + brightness + " to " + node);
            }
            activeNode = node;
            activeCamera = cameraId;
            failedNode = null;
            return true;
        } catch (IOException | ErrnoException | SecurityException error) {
            warn(path, error);
            return false;
        }
    }

    void turnOff(String cameraId) {
        if (!cameraId.equals(activeCamera)) {
            return;
        }
        String path = activeNode;
        activeNode = null;
        activeCamera = null;
        try {
            write(path, 0);
            failedNode = null;
        } catch (IOException | ErrnoException | SecurityException error) {
            warn(path, error);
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
