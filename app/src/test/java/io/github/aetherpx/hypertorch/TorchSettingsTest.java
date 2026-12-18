package io.github.aetherpx.hypertorch;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class TorchSettingsTest {
    private static final String NODE = TorchSettings.DEFAULTS.node();
    private static final int[][] RANGES = {
            {1, 1},
            {1, 20},
            {13, 500},
            {80, 100},
            {1, Integer.MAX_VALUE},
            {Integer.MAX_VALUE - 1, Integer.MAX_VALUE},
    };

    private static TorchSettings range(int minimum, int maximum) {
        return new TorchSettings(minimum, maximum, NODE);
    }

    @Test
    public void defaultConfigurationMatchesTheAdvertisedValues() {
        assertEquals(13, TorchSettings.DEFAULTS.minimum());
        assertEquals(130, TorchSettings.DEFAULTS.maximum());
        assertEquals("/sys/class/leds/led:torch_0/brightness", TorchSettings.DEFAULTS.node());
    }

    @Test
    public void positiveLevelsReachConfiguredBounds() {
        for (int[] bounds : RANGES) {
            TorchSettings settings = range(bounds[0], bounds[1]);
            assertEquals(0, settings.brightness(0));
            assertEquals(0, settings.brightness(-1));
            assertEquals(settings.minimum(), settings.brightness(1));
            assertEquals(settings.maximum(), settings.brightness(TorchSettings.LOGICAL_MAX));
            assertEquals(settings.maximum(), settings.brightness(TorchSettings.LOGICAL_MAX + 1));
        }
    }

    @Test
    public void levelsAreEvenlySpacedAcrossTheConfiguredRange() {
        // A span divisible by 99 gives every contiguous slider step the same integer width.
        int minimum = 100;
        int step = 4;
        int maximum = minimum + (TorchSettings.LOGICAL_MAX - 1) * step;
        TorchSettings settings = range(minimum, maximum);
        for (int level = 1; level <= TorchSettings.LOGICAL_MAX; level++) {
            assertEquals(minimum + (level - 1) * step, settings.brightness(level));
        }
    }

    @Test
    public void arbitraryRangesRemainMonotonicAndWithinBounds() {
        for (int[] bounds : RANGES) {
            TorchSettings settings = range(bounds[0], bounds[1]);
            int span = bounds[1] - bounds[0];
            int maxStep = (int) (((long) span + TorchSettings.LOGICAL_MAX - 2)
                    / (TorchSettings.LOGICAL_MAX - 1));
            int previous = 0;
            for (int level = 0; level <= TorchSettings.LOGICAL_MAX + 1; level++) {
                int value = settings.brightness(level);
                if (level == 0) {
                    assertEquals(0, value);
                } else {
                    assertTrue(value >= settings.minimum() && value <= settings.maximum());
                    assertTrue(value >= previous);
                    if (level > 1) {
                        assertTrue(value - previous <= maxStep);
                    }
                }
                previous = value;
            }
        }
    }

    @Test
    public void restoredLevelUsesTheSameQuantizationAsTheSlider() {
        float saved = 0.53f;
        int sliderLevel = (int) (saved * TorchSettings.LOGICAL_MAX);
        int restoredLevel = TorchSettings.rememberedLevel(saved);
        assertEquals(sliderLevel, restoredLevel);
        TorchSettings settings = range(80, 100);
        assertEquals(settings.brightness(sliderLevel), settings.brightness(restoredLevel));
        assertEquals(1, TorchSettings.rememberedLevel(0f));
        assertEquals(100, TorchSettings.rememberedLevel(1f));
        assertEquals(100, TorchSettings.rememberedLevel(Float.NaN));
    }

    @Test
    public void acceptsOnlyAbsoluteSysfsNodePaths() {
        assertTrue(TorchSettings.isNodePath(TorchSettings.DEFAULTS.node()));
        assertFalse(TorchSettings.isNodePath("/sys/class/../../data/brightness"));
        assertFalse(TorchSettings.isNodePath("/sys/class//brightness"));
        assertFalse(TorchSettings.isNodePath("/sys/class/brightness\n"));
        assertFalse(TorchSettings.isNodePath("/sys"));
        assertFalse(TorchSettings.isNodePath("/sys/class/leds/"));
    }

    @Test(expected = IllegalArgumentException.class)
    public void rejectsAnInvertedRange() {
        range(100, 1);
    }
}
