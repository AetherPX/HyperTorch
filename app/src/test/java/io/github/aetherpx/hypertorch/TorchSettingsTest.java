package io.github.aetherpx.hypertorch;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class TorchSettingsTest {
    private static final String NODE = TorchSettings.DEFAULTS.node();

    private static TorchSettings range(int minimum, int maximum) {
        return new TorchSettings(minimum, maximum, NODE);
    }

    @Test
    public void defaultConfigurationMatchesTheAdvertisedValues() {
        assertEquals(13, TorchSettings.DEFAULTS.minimum());
        assertEquals(500, TorchSettings.DEFAULTS.maximum());
        assertEquals("/sys/class/leds/led:torch_0/brightness", TorchSettings.DEFAULTS.node());
    }

    @Test
    public void customRangeScalesByMaximumAndClampsAtMinimum() {
        TorchSettings settings = range(13, 500);
        assertEquals(0, settings.brightness(0));
        assertEquals(13, settings.brightness(1)); // 5 clamped to the minimum
        assertEquals(13, settings.brightness(2)); // 10 clamped to the minimum
        assertEquals(15, settings.brightness(3));
        assertEquals(250, settings.brightness(50));
        assertEquals(500, settings.brightness(100));
        assertEquals(500, settings.brightness(150));
    }

    @Test
    public void customRangesWithLargeMinimumOrSmallSpanStillScale() {
        TorchSettings narrow = range(80, 100);
        assertEquals(80, narrow.brightness(80));
        assertEquals(81, narrow.brightness(81));
        assertEquals(100, narrow.brightness(100));

        TorchSettings smallSpan = range(1, 20);
        assertEquals(1, smallSpan.brightness(1)); // 0 clamped to the minimum
        assertEquals(2, smallSpan.brightness(10));
        assertEquals(20, smallSpan.brightness(100));

        TorchSettings fixed = range(50, 50);
        assertEquals(50, fixed.brightness(1));
        assertEquals(50, fixed.brightness(100));
    }

    @Test
    public void customRangesRemainMonotonicAndWithinBounds() {
        int[][] ranges = {
                {1, 1},
                {1, 20},
                {13, 500},
                {80, 100},
                {1, Integer.MAX_VALUE},
                {Integer.MAX_VALUE - 1, Integer.MAX_VALUE},
        };
        for (int[] bounds : ranges) {
            TorchSettings settings = range(bounds[0], bounds[1]);
            int previous = 0;
            for (int level = -1; level <= TorchSettings.LOGICAL_MAX + 1; level++) {
                int value = settings.brightness(level);
                if (level <= 0) {
                    assertEquals(0, value);
                } else {
                    assertTrue(value >= bounds[0] && value <= bounds[1]);
                    assertTrue(value >= previous);
                }
                previous = value;
            }
            assertEquals(bounds[1], settings.brightness(TorchSettings.LOGICAL_MAX));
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
    public void customRangeDoesNotOverflowWhenScaling() {
        TorchSettings settings = range(50, Integer.MAX_VALUE);
        assertEquals(1_073_741_823, settings.brightness(50));
        assertEquals(Integer.MAX_VALUE, settings.brightness(100));
        assertEquals(50, range(50, 50).brightness(1));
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
