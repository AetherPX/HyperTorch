package io.github.aetherpx.hypertorch;

import android.content.SharedPreferences;

import java.util.Map;

public record TorchSettings(int minimum, int maximum, String node) {
    public static final String GROUP = "torch_settings";
    public static final int LOGICAL_MAX = 100;
    public static final TorchSettings DEFAULTS = new TorchSettings(
            13, 500, "/sys/class/leds/led:torch_0/brightness");

    private static final String MINIMUM = "minimum";
    private static final String MAXIMUM = "maximum";
    private static final String NODE = "node";

    public TorchSettings {
        if (minimum < 1 || maximum < minimum || !isNodePath(node)) {
            throw new IllegalArgumentException("Invalid torch settings");
        }
    }

    public static boolean isNodePath(String path) {
        if (path == null || !path.startsWith("/sys/") || path.endsWith("/")) {
            return false;
        }
        for (String part : path.substring(5).split("/")) {
            if (part.isEmpty() || part.equals(".") || part.equals("..")) {
                return false;
            }
        }
        return path.chars().noneMatch(Character::isISOControl);
    }

    public static TorchSettings read(SharedPreferences prefs) {
        Map<String, ?> values = prefs.getAll();
        Object minimum = values.get(MINIMUM);
        Object maximum = values.get(MAXIMUM);
        Object node = values.get(NODE);
        try {
            return new TorchSettings(
                    minimum instanceof Integer value ? value : DEFAULTS.minimum,
                    maximum instanceof Integer value ? value : DEFAULTS.maximum,
                    node instanceof String value ? value : DEFAULTS.node);
        } catch (IllegalArgumentException invalid) {
            return DEFAULTS;
        }
    }

    public boolean save(SharedPreferences prefs) {
        return prefs.edit()
                .putInt(MINIMUM, minimum)
                .putInt(MAXIMUM, maximum)
                .putString(NODE, node)
                .commit();
    }

    public static int rememberedLevel(float ratio) {
        if (!Float.isFinite(ratio)) {
            return LOGICAL_MAX;
        }
        // Use the same integer percentage as MiFlashlightManager.asyncToggleFlashLight.
        return Math.max(1, Math.min(LOGICAL_MAX, (int) (ratio * LOGICAL_MAX)));
    }

    public int brightness(int level) {
        if (level <= 0) {
            return 0;
        }
        // Spread the positive slider levels evenly across the configured hardware range:
        // 1 writes minimum and LOGICAL_MAX writes maximum.
        int percent = Math.min(level, LOGICAL_MAX);
        return (int) (minimum + (long) (maximum - minimum) * (percent - 1) / (LOGICAL_MAX - 1));
    }
}
