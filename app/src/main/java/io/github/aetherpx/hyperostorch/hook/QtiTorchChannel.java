package io.github.aetherpx.hyperostorch.hook;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Pattern;

/** A current channel on leds-qti-flash. The camera driver controls its separate power switch. */
final class QtiTorchChannel {
    private static final Pattern CHANNEL = Pattern.compile("led:torch_[0-9]+");

    static boolean matches(Path node) {
        Path led = node.getParent();
        if (!node.endsWith("brightness") || led == null
                || !CHANNEL.matcher(led.getFileName().toString()).matches()) {
            return false;
        }
        try {
            // Reading the link does not require access to the target under /sys/bus/platform.
            return Files.readSymbolicLink(led.resolve("device/driver")).endsWith("leds-qti-flash");
        } catch (IOException | SecurityException ignored) {
            // The driver link can be hidden while the platform device still exposes its uevent.
            try {
                return Files.readAllLines(led.resolve("device/uevent"), StandardCharsets.US_ASCII)
                        .contains("DRIVER=leds-qti-flash");
            } catch (IOException | SecurityException unavailable) {
                return false;
            }
        }
    }

    @FunctionalInterface
    interface Write {
        void value(Path path, String value) throws IOException;
    }

    record Setting(Path node, String trigger, int previous, int staged) {
        void restore(Write write) throws IOException {
            // The HAL may already have cleaned up, or another client may have taken the torch.
            if (brightness(node) != staged || (trigger != null && !trigger.equals(selectedTrigger(node)))) {
                return;
            }
            if (previous > 0 || "none".equals(trigger)) {
                write.value(node, Integer.toString(previous));
            } else {
                // On marble's LED core, reselecting the attached trigger resets brightness and
                // reattaches it under the trigger lock. Writing 0 to brightness would detach it.
                write.value(node.resolveSibling("trigger"), trigger);
            }
        }
    }

    static Setting stage(Path node, int value, Write write) throws IOException {
        int previous = brightness(node);
        String trigger = null;
        if (previous == 0) {
            trigger = selectedTrigger(node);
            if (!trigger.equals("none") && !Files.isWritable(node.resolveSibling("trigger"))) {
                throw new IOException("Cannot restore idle LED trigger " + trigger + " if Camera2 rejects ON");
            }
        }
        // Even if the cached brightness equals value, switch OFF cleared the configured bit.
        write.value(node, Integer.toString(value));
        int staged = value;
        try {
            staged = brightness(node); // The driver may clamp a configured range to its hardware limit.
        } catch (IOException | SecurityException ignored) {
            // Still return the rollback information if the readback became unavailable.
        }
        return new Setting(node, trigger, previous, staged);
    }

    private static int brightness(Path node) throws IOException {
        try {
            int value = Integer.parseInt(readLine(node));
            if (value >= 0) {
                return value;
            }
        } catch (NumberFormatException ignored) {
            // Not a readable LED current value.
        }
        throw new IOException("Invalid LED brightness in " + node);
    }

    private static String selectedTrigger(Path node) throws IOException {
        String triggers = readLine(node.resolveSibling("trigger"));
        for (String name : triggers.split("\\s+")) {
            if (name.length() > 2 && name.startsWith("[") && name.endsWith("]")) {
                return name.substring(1, name.length() - 1);
            }
        }
        throw new IOException("No selected LED trigger for " + node);
    }

    private static String readLine(Path path) throws IOException {
        try (BufferedReader reader = Files.newBufferedReader(path, StandardCharsets.US_ASCII)) {
            String line = reader.readLine();
            return line == null ? "" : line.trim();
        }
    }
}
